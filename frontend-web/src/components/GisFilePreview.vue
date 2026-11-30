<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'

const props = defineProps<{ kind: 'GLB' | 'GeoJSON' | '3D Tiles'; url: string; tilesRoot?: string }>()
const host = ref<HTMLDivElement>()
const loading = ref(true)
const error = ref('')
const abort = new AbortController()
let disposed = false
let cleanup = () => {}
let reset = () => {}

const headers = { Authorization: `Bearer ${localStorage.getItem('dc_token') || ''}` }

async function readFile(url: string) {
  const response = await fetch(url, { headers, signal: abort.signal })
  if (!response.ok) throw new Error(`无法读取预览文件（HTTP ${response.status}）。`)
  return response
}

async function loadModel(container: HTMLDivElement) {
  const [three, { GLTFLoader }, { OrbitControls }, response] = await Promise.all([
    import('three'), import('three/addons/loaders/GLTFLoader.js'),
    import('three/addons/controls/OrbitControls.js'), readFile(props.url)
  ])
  const bytes = await response.arrayBuffer()
  if (disposed) return
  if (bytes.byteLength < 12 || new DataView(bytes).getUint32(0, true) !== 0x46546c67) {
    throw new Error('此文件不是有效的 GLB 模型。')
  }
  const manager = new three.LoadingManager()
  manager.setURLModifier(url => {
    if (/^(blob:|data:)/i.test(url)) return url
    throw new Error('GLB 包含外部资源引用，请使用内嵌资源的 GLB。')
  })
  const { scene: model } = await new GLTFLoader(manager).parseAsync(bytes, '')
  const disposeModel = () => {
    const resources = new Set<any>()
    model.traverse((object: any) => {
      if (object.geometry) resources.add(object.geometry)
      for (const material of [].concat(object.material || [])) {
        for (const value of Object.values(material)) if ((value as any)?.isTexture) resources.add(value)
        resources.add(material)
      }
    })
    for (const resource of resources) resource.dispose()
  }
  if (disposed) { disposeModel(); return }
  cleanup = disposeModel
  const bounds = new three.Box3().setFromObject(model)
  if (bounds.isEmpty()) throw new Error('模型中没有可预览的几何对象。')
  const sphere = bounds.getBoundingSphere(new three.Sphere())
  const radius = Math.max(sphere.radius, 0.01)
  if (!Number.isFinite(radius)) throw new Error('模型的几何范围无效。')

  const scene = new three.Scene()
  scene.background = new three.Color('#142332')
  scene.add(model, new three.HemisphereLight(0xf2f8ff, 0x526578, 2))
  const key = new three.DirectionalLight(0xfff5df, 2.8)
  key.position.set(3, 5, 4)
  scene.add(key)
  const camera = new three.PerspectiveCamera(42, 1, radius / 1000, radius * 1000)
  const renderer = new three.WebGLRenderer({ antialias: true })
  renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2))
  renderer.domElement.setAttribute('aria-label', 'GLB 三维模型')
  container.append(renderer.domElement)
  const controls = new OrbitControls(camera, renderer.domElement)
  const render = () => renderer.render(scene, camera)
  controls.addEventListener('change', render)
  let firstResize = true
  reset = () => {
    const slope = Math.tan(three.MathUtils.degToRad(camera.fov / 2))
    const distance = radius * 1.35 / Math.min(slope, slope * camera.aspect)
    camera.position.copy(sphere.center).addScaledVector(new three.Vector3(1, 0.65, 1).normalize(), distance)
    controls.target.copy(sphere.center)
    controls.update()
    render()
  }
  const observer = new ResizeObserver(() => {
    const { clientWidth: width, clientHeight: height } = container
    if (!width || !height) return
    camera.aspect = width / height
    camera.updateProjectionMatrix()
    renderer.setSize(width, height)
    if (firstResize) { firstResize = false; reset() } else render()
  })
  observer.observe(container)
  cleanup = () => {
    observer.disconnect()
    controls.dispose()
    disposeModel()
    renderer.dispose()
    renderer.forceContextLoss()
    renderer.domElement.remove()
  }
}

async function loadMap(container: HTMLDivElement) {
  const [C] = await Promise.all([import('cesium'), import('cesium/Build/Cesium/Widgets/widgets.css')])
  if (disposed) return
  const viewer = new C.Viewer(container, {
    baseLayer: false, baseLayerPicker: false, geocoder: false, animation: false, timeline: false,
    homeButton: false, sceneModePicker: false, navigationHelpButton: false,
    fullscreenButton: false, infoBox: false, selectionIndicator: false, requestRenderMode: true,
    showRenderLoopErrors: false
  })
  viewer.scene.globe.baseColor = C.Color.fromCssColorString('#24374a')
  viewer.scene.backgroundColor = C.Color.fromCssColorString('#142332')
  cleanup = () => { if (!viewer.isDestroyed()) viewer.destroy() }
  if (props.kind === 'GeoJSON') {
    const source = await C.GeoJsonDataSource.load(await (await readFile(props.url)).json(), {
      stroke: C.Color.DEEPSKYBLUE, fill: C.Color.DEEPSKYBLUE.withAlpha(0.3), markerColor: C.Color.DEEPSKYBLUE
    })
    if (disposed) return
    if (!source.entities.values.length) throw new Error('GeoJSON 中没有可显示的要素。')
    await viewer.dataSources.add(source)
    if (disposed) return
    reset = () => { void viewer.zoomTo(source) }
    if (!await viewer.zoomTo(source) && !disposed) throw new Error('无法定位 GeoJSON，请检查要素坐标。')
    return
  }

  const root = new URL(props.tilesRoot!, location.origin)
  const resource = new C.Resource({
    url: new URL(props.url, location.origin).href, headers,
    proxy: {
      getURL(value: string) {
        const url = new URL(value, location.origin)
        if (url.origin !== root.origin || !url.pathname.startsWith(root.pathname)) {
          const detail = '瓦片引用超出解压目录，无法加载。'
          error.value = detail
          throw new Error(detail)
        }
        return url.href
      }
    }
  })
  const tileset = await C.Cesium3DTileset.fromUrl(resource)
  if (disposed) { tileset.destroy(); return }
  const { center, radius } = tileset.boundingSphere
  const extent = C.Cartesian3.magnitude(center) + radius
  if (!Number.isFinite(extent) || extent < 1_000_000) {
    tileset.destroy()
    throw new Error('无法定位 3D Tiles，请检查数据集是否含有有效的地球坐标。')
  }
  tileset.tileFailed.addEventListener(({ url, message }) => {
    const name = url?.split('?')[0].split('/').at(-1) || '子瓦片'
    error.value = `无法加载 ${name}。${String(message || '').includes('404') ? '解压目录中缺少该文件。' : '请检查文件及其相对路径。'}`
  })
  viewer.scene.primitives.add(tileset)
  reset = () => { void viewer.zoomTo(tileset) }
  if (!await viewer.zoomTo(tileset) && !disposed) throw new Error('无法定位 3D Tiles。')
}

onMounted(async () => {
  try {
    if (props.kind === 'GLB') await loadModel(host.value!)
    else await loadMap(host.value!)
  } catch (cause) {
    if (!disposed) {
      cleanup()
      cleanup = () => {}
      error.value = cause instanceof Error ? cause.message : '无法加载预览，请检查文件格式。'
    }
  } finally {
    if (!disposed) loading.value = false
  }
})

onUnmounted(() => {
  disposed = true
  abort.abort()
  cleanup()
})
</script>

<template>
  <div class="gis-preview">
    <div class="gis-preview-controls">
      <div class="gis-preview-hint">
        <span class="gis-kind-tag">{{ kind }}</span>
        <span>{{ kind === 'GLB' ? '左键拖动旋转 · 右键平移 · 滚轮缩放' : '左键拖动平移 · 右键/滚轮缩放' }}</span>
      </div>
      <a-button size="small" :disabled="loading" @click="reset()">复位视角</a-button>
    </div>
    <p v-if="error" role="alert" class="gis-preview-error">{{ error }}</p>
    <div class="gis-preview-stage" :aria-busy="loading">
      <div ref="host" class="gis-preview-canvas" />
      <div v-if="loading" class="gis-preview-loading" role="status">
        <a-spin />
        <span>正在加载 {{ kind }} 空间预览…</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.gis-preview-controls {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding-bottom: 10px;
}
.gis-preview-hint {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--text-muted);
}
.gis-kind-tag {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: 4px;
  font-size: 11px;
  font-weight: 600;
  color: #7dd3fc;
  background: rgba(56, 189, 248, 0.14);
  border: 1px solid rgba(56, 189, 248, 0.3);
}
.gis-preview-stage {
  position: relative;
  height: clamp(320px, 60vh, 720px);
  background: #0c1828;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  overflow: hidden;
}
.gis-preview-canvas { position: absolute; inset: 0; }
.gis-preview-canvas :deep(canvas) { display: block; }
.gis-preview-loading {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  gap: 10px;
  font-size: 12.5px;
  color: var(--text-secondary);
  background: rgba(12, 24, 40, 0.94);
}
.gis-preview-error {
  margin: 0 0 10px;
  color: #fde68a;
  background: rgba(251, 191, 36, 0.1);
  border: 1px solid rgba(251, 191, 36, 0.28);
  border-left: 3px solid #f59e0b;
  border-radius: 6px;
  padding: 8px 12px;
  font-size: 12.5px;
  overflow-wrap: anywhere;
}
</style>
