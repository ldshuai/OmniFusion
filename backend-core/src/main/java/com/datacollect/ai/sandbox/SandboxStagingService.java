package com.datacollect.ai.sandbox;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.datasource.FileResourceService;
import com.datacollect.governance.mcp.ToolRegistry.ToolCallContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Service
public class SandboxStagingService {
    static final long BYTES = 5L << 30;
    static final int FILES = 2000;
    private final JdbcTemplate jdbc;
    private final GisAccess access;
    private final GisStorage storage;
    private final ObjectMapper json;
    private final Environment env;
    private final GisDataSources sources;

    public SandboxStagingService(JdbcTemplate jdbc, GisAccess access, GisStorage storage,
                                 ObjectMapper json, Environment env, GisDataSources sources) {
        this.sources=sources;
        this.jdbc = jdbc;
        this.access = access;
        this.storage = storage;
        this.json = json;
        this.env = env;
    }

    record Input(long id, String group, String relative, String bucket, String key, long bytes) {}
    record Location(String thread, UUID conversation, long owner) {}

    Location locate(ToolCallContext ctx) {
        UUID conversation = GisAccess.id(ctx.scopeRef());
        var rows = jdbc.queryForList("""
            SELECT thread_id FROM ai_conversation WHERE id=? AND owner_id=? AND deleted_at IS NULL
            AND agent IN ('data-governance','data-governance-private')
            """, String.class, conversation, ctx.ownerId());
        if (rows.size()!=1 || !rows.get(0).matches("[a-zA-Z0-9_-]{1,128}"))
            throw new BusinessException(403, "会话不存在或无权访问");
        return new Location(rows.get(0), conversation, ctx.ownerId());
    }

    public Map<String,Object> stage(ToolCallContext ctx, Map<String,Object> args) throws Exception {
        if (!access.accepting()) throw new BusinessException(403, "GIS 未启用");
        if (!Set.of("fileIds","folderPaths","recursive","ttlSeconds","datasourceIds","writeDatasourceIds").containsAll(args.keySet()))
            throw new BusinessException("无效的 GIS 输入参数，不接受外部身份参数");
        var location = locate(ctx);
        var actor = access.actor(location.owner());
        var ids = (List<?>)args.getOrDefault("fileIds", List.of());
        var folders = (List<?>)args.getOrDefault("folderPaths", List.of());
        int ttl = ((Number)args.getOrDefault("ttlSeconds",900)).intValue();
        if (ttl<60 || ttl>3600 || folders.size()>FILES || ids.size()>FILES)
            throw new BusinessException("资源数量或有效期超限");
        var refs=GisDataSources.references(args);
        var databases=sources.manifest(actor,refs);
        List<Input> inputs = !refs.isEmpty() && ids.isEmpty() && folders.isEmpty() ? List.of() : resolve(actor, ids, folders, !Boolean.FALSE.equals(args.get("recursive")));
        UUID job = UUID.randomUUID();
        Instant expiry = write(location.thread(), job, inputs, databases, ttl);
        jdbc.update("""
            INSERT INTO ai_gis_job(job_id,owner_id,conversation_id,thread_id,stage_run_id,delivery_key,
                                   inputs,ttl_seconds,download_expires_at,datasource_refs)
            VALUES(?,?,?,?,?,?,?::jsonb,?,?,?::jsonb)
            """,job,location.owner(),location.conversation(),location.thread(),GisAccess.id(ctx.requestId()),
                "gis-completed:"+job,json.writeValueAsString(inputs),ttl,Timestamp.from(expiry),json.writeValueAsString(refs));
        return Map.of("datasources",GisDataSources.metadata(databases),"jobId",job,"execution_state","staged","downloadExpiresAt",expiry.toString(),
                "files",Map.of("totalFiles",inputs.size(),"totalBytes",inputs.stream().mapToLong(Input::bytes).sum(),
                        "groups",inputs.stream().map(Input::group).distinct().toList()));
    }

    private static String folder(Object raw) {
        if (!(raw instanceof String value) || value.isBlank() || value.trim().equals("/"))
            throw new BusinessException("禁止展开根目录或空目录");
        return FileResourceService.folderPath(value.trim());
    }

    private static final String DIR = "(rtrim(coalesce(folder_path,'/'),'/') || '/')";
    private static final String SELECT = "SELECT id,name,folder_path,archive_root,bucket,object_key,size_bytes,created_by FROM ds_file_resource WHERE ";

    List<Input> resolve(AuthPrincipal actor, List<?> ids, List<?> folders, boolean recursive) throws Exception {
        var selected = new LinkedHashMap<Long,Input>();
        var groups = new LinkedHashMap<String,String>();
        for (String root: folders.stream().map(SandboxStagingService::folder).sorted().distinct().toList()) {
            if (recursive && groups.containsKey(root)) continue;
            var rows = jdbc.queryForList(SELECT + (recursive ? "starts_with("+DIR+",?)" : DIR+"=?")
                    + " ORDER BY id LIMIT 2001",root);
            if (rows.isEmpty()) throw new BusinessException(404,"所选目录为空");
            for (var row: rows) add(actor, row, root, groups, selected);
        }
        Set<Long> missing=new LinkedHashSet<>();
        for (Object value: ids) {
            if (!(value instanceof Number n) || n.longValue()<=0) throw new BusinessException("无效文件 ID");
            if (!selected.containsKey(n.longValue())) missing.add(n.longValue());
        }
        for (var row:byId(missing)) {
            String dir=FileResourceService.folderPath((String)row.get("folder_path"));
            String archive=(String)row.get("archive_root");
            String root=archive==null ? dir : FileResourceService.folderPath(archive);
            add(actor,row,dir.startsWith(root)?root:dir,groups,selected);
        }
        validate(selected.values());
        return List.copyOf(selected.values());
    }

    private List<Map<String,Object>> byId(Set<Long> ids) {
        if (ids.isEmpty()) return List.of();
        String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));
        var rows=jdbc.queryForList(SELECT+"id IN ("+placeholders+") ORDER BY id",ids.toArray());
        if (rows.size()!=ids.size()) throw new BusinessException(404,"文件不存在");
        return rows;
    }

    private void add(AuthPrincipal actor, Map<String,Object> row, String root,
                     Map<String,String> groups, Map<Long,Input> selected) throws Exception {
        authorize(actor,row);
        long id=((Number)row.get("id")).longValue();
        if (selected.containsKey(id)) return;
        if (selected.size()>=FILES) throw new BusinessException("最多 2000 个输入文件");
        String dir=FileResourceService.folderPath((String)row.get("folder_path"));
        String name=(String)row.get("name");
        if (!dir.startsWith(root) || name.contains("/") || name.isBlank()) throw new BusinessException("无效文件路径");
        FileResourceService.folderPath(name);
        String group=groups.computeIfAbsent(root, path -> {
            String base=path.equals("/") ? "files" : Path.of(path).getFileName().toString();
            String label=base;
            Path parent=Path.of(path).getParent();
            while (groups.containsValue(label) && parent!=null && parent.getFileName()!=null) {
                label=parent.getFileName()+"_"+label;
                parent=parent.getParent();
            }
            for (int i=2;groups.containsValue(label);i++) label=i+"_"+base;
            return label;
        });
        String bucket=(String)row.get("bucket"), key=(String)row.get("object_key");
        long size=row.get("size_bytes") instanceof Number n ? n.longValue() : storage.size(bucket,key);
        selected.put(id,new Input(id,group,dir.substring(root.length())+name,bucket,key,size));
    }

    static void authorize(AuthPrincipal actor, Map<String,Object> row) {
        if (!actor.isAdmin() && !actor.hasPermission("governance.gis.files.all")
                && (!(row.get("created_by") instanceof Number creator) || creator.longValue()!=actor.userId()))
            throw new BusinessException(403,"无权下发所选文件");
    }

    static void validate(Collection<Input> inputs) {
        if (inputs.isEmpty() || inputs.size()>FILES) throw new BusinessException("请选择 1 至 2000 个文件");
        long size=0;
        var paths=new HashSet<String>();
        for (Input input:inputs) {
            if (input.bytes()<0 || input.bytes()>BYTES-size) throw new BusinessException("输入超过 5 GiB");
            size+=input.bytes();
            if (!paths.add(input.group()+"/"+input.relative())) throw new BusinessException("输入路径冲突");
        }
        for (String path: paths) {
            if (!path.toLowerCase(Locale.ROOT).endsWith(".shp")) continue;
            for (String suffix:List.of(".shx",".dbf")) {
                String companion=path.substring(0,path.length()-4)+suffix;
                if (paths.stream().noneMatch(companion::equalsIgnoreCase))
                    throw new BusinessException("Shapefile 缺少 "+suffix+"，请选取完整目录");
            }
        }
    }

    // Called immediately before execution, including after a long queue wait.
    public void prepare(UUID job) throws Exception {
        var rows=jdbc.queryForList("""
            SELECT j.* FROM ai_gis_job j JOIN ai_conversation c ON c.id=j.conversation_id
            WHERE j.job_id=? AND j.execution_state='queued' AND c.deleted_at IS NULL
            AND c.owner_id=j.owner_id AND c.thread_id=j.thread_id AND c.agent IN ('data-governance','data-governance-private')
            """, job);
        if (rows.size()!=1) throw new BusinessException(409,"任务不可执行");
        var row=rows.get(0);
        var actor=access.actor(((Number)row.get("owner_id")).longValue());
        var inputs=List.of(json.readValue(row.get("inputs").toString(),Input[].class));
        Map<Long,Input> expected=new HashMap<>();
        for (Input input:inputs) expected.put(input.id(),input);
        for (var file:byId(expected.keySet())) {
            authorize(actor,file);
            Input original=expected.get(((Number)file.get("id")).longValue());
            if (!original.bucket().equals(file.get("bucket")) || !original.key().equals(file.get("object_key"))
                    || file.get("size_bytes") instanceof Number size && size.longValue()!=original.bytes())
                throw new BusinessException(409,"文件已变化");
        }
        int ttl=(int)row.get("ttl_seconds");
        var refs=List.of(json.readValue(row.get("datasource_refs").toString(),GisDataSources.Ref[].class));
        Instant expiry=write((String)row.get("thread_id"),job,inputs,sources.manifest(actor,refs),ttl);
        if (jdbc.update("UPDATE ai_gis_job SET download_expires_at=? WHERE job_id=? AND execution_state='queued'",
                Timestamp.from(expiry),job)!=1) throw new BusinessException(409,"任务状态已变更");
    }

    static String threadDirectory(String thread) {
        if (!thread.matches("[a-zA-Z0-9_-]{1,128}")) throw new BusinessException("无效线程");
        // Match DeerFlow thread_directory_name on case-insensitive filesystems.
        return thread.equals(thread.toLowerCase(Locale.ROOT)) ? thread :
                "~"+HexFormat.of().formatHex(thread.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private Instant write(String thread, UUID job, List<Input> inputs, List<Map<String,Object>> databases, int ttl) throws Exception {
        var client=inputs.isEmpty() ? null : storage.signer();
        Instant start=Instant.now(), expiry=start.plusSeconds(ttl);
        List<Map<String,Object>> items=new ArrayList<>();
        for (Input input:inputs) {
            items.add(Map.of("file_id",input.id(),"relative_path",input.relative(),"group",input.group(),
                    "size_bytes",input.bytes(),"download_url",storage.sign(client,input.bucket(),input.key(),ttl)));
        }
        String body=json.writeValueAsString(Map.of("generated_at",start.toString(),
                "expires_at",expiry.toString(),"items",items));
        Path root=Path.of(env.getRequiredProperty("OMNI_DEERFLOW_HOME")).toRealPath();
        String threadDir=threadDirectory(thread);
        Path base=directory(root,"users",access.userId(),"threads",threadDir,"user-data");
        int gid=env.getProperty("GIS_SANDBOX_GID",Integer.class,1000);
        Path parent=directory(base,"workspace",".gis-context");
        Path context=directory(parent,job.toString());
        Path output=directory(base,"outputs",job.toString());
        for (Path path:List.of(parent,context,output)) {
            Files.setAttribute(path,"unix:gid",gid,LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(path,"unix:mode",path.equals(output)?02770:0770,LinkOption.NOFOLLOW_LINKS);
        }
        if (!items.isEmpty()) writeManifest(context,gid,"files.json",body);
        if (!databases.isEmpty()) writeManifest(context,gid,"datasources.json",
                json.writeValueAsString(Map.of("generated_at",start.toString(),"datasources",databases)));
        return expiry;
    }

    private static void writeManifest(Path context,int gid,String name,String body) throws Exception {
        Path tmp=Files.createTempFile(context,".stage-", ".tmp");
        try {
            Files.writeString(tmp,body,LinkOption.NOFOLLOW_LINKS,StandardOpenOption.WRITE);
            Files.setAttribute(tmp,"unix:gid",gid,LinkOption.NOFOLLOW_LINKS);
            Files.setPosixFilePermissions(tmp,PosixFilePermissions.fromString("rw-r-----"));
            Files.move(tmp,context.resolve(name),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    static Path directory(Path root,String... segments) throws Exception {
        for (String segment:segments) {
            if (!segment.matches("[~a-zA-Z0-9_.-]+") || segment.equals(".") || segment.equals(".."))
                throw new BusinessException("路径无效");
            root=root.resolve(segment);
            try { Files.createDirectory(root); } catch(FileAlreadyExistsException existing) {
                if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) throw new BusinessException("目录无效");
            }
        }
        return root;
    }
}
