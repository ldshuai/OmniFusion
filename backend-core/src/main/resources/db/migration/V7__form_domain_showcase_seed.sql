-- V6__form_domain_showcase_seed.sql
-- 数据填报采集四大专题演示数据固化（测绘地理 / 气象水文 / 电磁频谱 / 导航视频）
-- 包含：8张目标业务表、8套专业模板、8条填报任务、28条跨近30天提交审核记录、6个批量导入任务与10条异常明细

-- ==================== 1. 清理杂乱的未命名草稿模板 ====================
DELETE FROM form_template
WHERE name = '未命名填报模板'
  AND id NOT IN (SELECT DISTINCT template_id FROM form_task);

-- ==================== 2. 创建四大专题 8 张目标业务表 ====================
CREATE TABLE IF NOT EXISTS form_geo_control_points (
    id            BIGSERIAL PRIMARY KEY,
    point_code    VARCHAR(64),
    coord_sys     VARCHAR(32),
    terrain_type  VARCHAR(64),
    elevation_m   DOUBLE PRECISION,
    accuracy_cm   DOUBLE PRECISION,
    location      VARCHAR(128),
    survey_date   DATE,
    verify_date   DATE,
    site_photo    VARCHAR(255),
    field_notes   TEXT,
    created_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_geo_terrain_survey (
    id            BIGSERIAL PRIMARY KEY,
    map_sheet_no  VARCHAR(64),
    feature_type  VARCHAR(64),
    location      VARCHAR(128),
    length_m      DOUBLE PRECISION,
    height_m      DOUBLE PRECISION,
    verify_result VARCHAR(32),
    survey_date   DATE,
    created_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_meteo_marine_obs (
    id             BIGSERIAL PRIMARY KEY,
    sea_zone       VARCHAR(64),
    station_code   VARCHAR(64),
    obs_date       DATE,
    location       VARCHAR(128),
    pressure_hpa   DOUBLE PRECISION,
    wind_speed_ms  DOUBLE PRECISION,
    wave_height_m  DOUBLE PRECISION,
    visibility_km  DOUBLE PRECISION,
    weather_phenom VARCHAR(255),
    alert_level    VARCHAR(32),
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_hydro_tide_current (
    id             BIGSERIAL PRIMARY KEY,
    tide_station   VARCHAR(64),
    location       VARCHAR(128),
    tide_height_m  DOUBLE PRECISION,
    current_speed  DOUBLE PRECISION,
    current_dir    VARCHAR(32),
    water_temp_c   DOUBLE PRECISION,
    salinity_psu   DOUBLE PRECISION,
    start_date     DATE,
    end_date       DATE,
    device_notes   TEXT,
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_em_spectrum_monitor (
    id             BIGSERIAL PRIMARY KEY,
    monitor_site   VARCHAR(64),
    band_name      VARCHAR(64),
    center_freq    DOUBLE PRECISION,
    bandwidth_khz  DOUBLE PRECISION,
    field_strength DOUBLE PRECISION,
    snr_db         DOUBLE PRECISION,
    modulation     VARCHAR(32),
    location       VARCHAR(128),
    waterfall_img  VARCHAR(255),
    obs_date       DATE,
    eval_notes     TEXT,
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_em_emitter_registry (
    id             BIGSERIAL PRIMARY KEY,
    emitter_code   VARCHAR(64),
    band_group     VARCHAR(32),
    freq_mhz       DOUBLE PRECISION,
    prf_hz         DOUBLE PRECISION,
    location       VARCHAR(128),
    threat_level   VARCHAR(32),
    check_status   VARCHAR(32),
    found_date     DATE,
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_nav_gnss_inspect (
    id               BIGSERIAL PRIMARY KEY,
    station_code     VARCHAR(64),
    constellations   VARCHAR(255),
    horiz_err_cm     DOUBLE PRECISION,
    vert_err_cm      DOUBLE PRECISION,
    availability_pct DOUBLE PRECISION,
    location         VARCHAR(128),
    alarm_status     VARCHAR(32),
    inspect_date     DATE,
    created_at       TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_nav_video_patrol (
    id               BIGSERIAL PRIMARY KEY,
    sortie_code      VARCHAR(64),
    payload_type     VARCHAR(64),
    resolution       VARCHAR(32),
    location         VARCHAR(128),
    duration_min     DOUBLE PRECISION,
    bitrate_mbps     DOUBLE PRECISION,
    video_clip       VARCHAR(255),
    patrol_date      DATE,
    target_summary   TEXT,
    created_at       TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 3. 幂等灌入 8 套专业模板、任务、28 条提交审核记录与 6 个导入任务 ====================
DO $$
DECLARE
    v_ds_id BIGINT;
    t_geo1 BIGINT; t_geo2 BIGINT;
    t_met1 BIGINT; t_met2 BIGINT;
    t_em1  BIGINT; t_em2  BIGINT;
    t_nav1 BIGINT; t_nav2 BIGINT;
    k_geo1 BIGINT; k_geo2 BIGINT;
    k_met1 BIGINT; k_met2 BIGINT;
    k_em1  BIGINT; k_em2  BIGINT;
    k_nav1 BIGINT; k_nav2 BIGINT;
    j_id   BIGINT;
BEGIN
    SELECT COALESCE(MIN(id), 1) INTO v_ds_id FROM ds_datasource;

    -- 若已执行过本专题种子，则跳过重复灌入
    IF EXISTS (SELECT 1 FROM form_template WHERE name = '【测绘地理】控制点外业踏勘与高程成果表') THEN
        RETURN;
    END IF;

    -- ---------- 3.1 测绘地理 (2套) ----------
    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【测绘地理】控制点外业踏勘与高程成果表', 'MANUAL', v_ds_id, 'form_geo_control_points',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "point_code", "label": "控制点编号", "widget": "INPUT", "required": true, "pattern": "^GCP-[A-Z0-9-]+$"},
            {"key": "coord_sys", "label": "基准坐标系", "widget": "SELECT", "required": true, "options": ["CGCS2000", "WGS84", "地方独立坐标系"]},
            {"key": "terrain_type", "label": "地貌类别", "widget": "SELECT", "required": true, "options": ["海岸岛礁", "山地丘陵", "平原城镇", "滩涂湿地"]},
            {"key": "elevation_m", "label": "实测高程(m)", "widget": "NUMBER", "required": true, "min": -50, "max": 6000},
            {"key": "accuracy_cm", "label": "点位中误差(cm)", "widget": "NUMBER", "required": true, "min": 0.1, "max": 50},
            {"key": "location", "label": "点位经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "survey_date", "label": "外业实测日期", "widget": "DATE", "required": true},
            {"key": "verify_date", "label": "内业复核日期", "widget": "DATE", "required": true},
            {"key": "site_photo", "label": "点之记影像附件", "widget": "FILE", "required": false},
            {"key": "field_notes", "label": "通视条件与踏勘纪要", "widget": "RICHTEXT", "required": false}
          ],
          "logicRules": [
            {"expr": "verify_date >= survey_date", "message": "内业复核日期不能早于外业实测日期"}
          ]
        }'::jsonb, 1
    ) RETURNING id INTO t_geo1;

    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【测绘地理】岸线地形与障碍物要素核查表', 'DATASOURCE', v_ds_id, 'form_geo_terrain_survey',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "map_sheet_no", "label": "标准图幅号", "widget": "INPUT", "required": true},
            {"key": "feature_type", "label": "地理要素类型", "widget": "SELECT", "required": true, "options": ["人工岸线", "自然岩岸", "暗礁浅滩", "高大建构筑物", "桥梁净空"]},
            {"key": "location", "label": "要素中心经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "length_m", "label": "延展长度(m)", "widget": "NUMBER", "required": false, "min": 0, "max": 50000},
            {"key": "height_m", "label": "净高/水深(m)", "widget": "NUMBER", "required": true, "min": -200, "max": 1000},
            {"key": "verify_result", "label": "外业核查结论", "widget": "SELECT", "required": true, "options": ["图实相符", "岸线变迁需修测", "新增障碍物", "已拆除"]},
            {"key": "survey_date", "label": "核查日期", "widget": "DATE", "required": true}
          ],
          "logicRules": []
        }'::jsonb, 1
    ) RETURNING id INTO t_geo2;

    -- ---------- 3.2 气象水文 (2套) ----------
    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【气象水文】海区气象要素与风浪实测日报表', 'DATASOURCE', v_ds_id, 'form_meteo_marine_obs',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "sea_zone", "label": "责任海区", "widget": "SELECT", "required": true, "options": ["东湾近海", "台湾海峡北段", "舟山外海", "南海北部"]},
            {"key": "station_code", "label": "浮标/气象站编号", "widget": "INPUT", "required": true},
            {"key": "obs_date", "label": "观测日期", "widget": "DATE", "required": true},
            {"key": "location", "label": "观测点经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "pressure_hpa", "label": "海平面气压(hPa)", "widget": "NUMBER", "required": true, "min": 880, "max": 1080},
            {"key": "wind_speed_ms", "label": "实测风速(m/s)", "widget": "NUMBER", "required": true, "min": 0, "max": 75},
            {"key": "wave_height_m", "label": "有效波高(m)", "widget": "NUMBER", "required": true, "min": 0, "max": 25},
            {"key": "visibility_km", "label": "海面能见度(km)", "widget": "NUMBER", "required": true, "min": 0, "max": 50},
            {"key": "weather_phenom", "label": "观测天气现象", "widget": "CHECKBOX", "required": false, "options": ["海雾", "阵雨", "雷暴", "大风", "涌浪", "晴朗"]},
            {"key": "alert_level", "label": "海况预警级别", "widget": "SELECT", "required": true, "options": ["正常", "蓝色预警", "黄色预警", "橙色预警", "红色预警"]}
          ],
          "logicRules": []
        }'::jsonb, 1
    ) RETURNING id INTO t_met1;

    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【气象水文】水文潮位与海流剖面专项观测表', 'MANUAL', v_ds_id, 'form_hydro_tide_current',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "tide_station", "label": "验潮/海流站名称", "widget": "INPUT", "required": true},
            {"key": "location", "label": "测站经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "tide_height_m", "label": "实测潮高(m)", "widget": "NUMBER", "required": true, "min": -3, "max": 12},
            {"key": "current_speed", "label": "表层流速(m/s)", "widget": "NUMBER", "required": true, "min": 0, "max": 6},
            {"key": "current_dir", "label": "主海流方向", "widget": "SELECT", "required": true, "options": ["东北(NE)", "东南(SE)", "西南(SW)", "西北(NW)", "正北(N)", "正南(S)"]},
            {"key": "water_temp_c", "label": "表层海水温度(℃)", "widget": "NUMBER", "required": true, "min": -2, "max": 40},
            {"key": "salinity_psu", "label": "海水盐度(PSU)", "widget": "NUMBER", "required": true, "min": 0, "max": 45},
            {"key": "start_date", "label": "剖面观测起日", "widget": "DATE", "required": true},
            {"key": "end_date", "label": "剖面观测止日", "widget": "DATE", "required": true},
            {"key": "device_notes", "label": "ADCP 仪器工况与备注", "widget": "RICHTEXT", "required": false}
          ],
          "logicRules": [
            {"expr": "end_date >= start_date", "message": "观测结束日期不能早于开始日期"}
          ]
        }'::jsonb, 1
    ) RETURNING id INTO t_met2;

    -- ---------- 3.3 电磁频谱 (2套) ----------
    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【电磁频谱】重点频段电磁环境态势监测表', 'MANUAL', v_ds_id, 'form_em_spectrum_monitor',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "monitor_site", "label": "频谱监测站名", "widget": "INPUT", "required": true},
            {"key": "band_name", "label": "监测频段分类", "widget": "SELECT", "required": true, "options": ["HF短波", "VHF甚高频", "UHF特高频", "L波段", "S波段", "X波段"]},
            {"key": "center_freq", "label": "中心频率(MHz)", "widget": "NUMBER", "required": true, "min": 1, "max": 40000},
            {"key": "bandwidth_khz", "label": "占用带宽(kHz)", "widget": "NUMBER", "required": true, "min": 1, "max": 500000},
            {"key": "field_strength", "label": "实测场强(dBμV/m)", "widget": "NUMBER", "required": true, "min": -20, "max": 160},
            {"key": "snr_db", "label": "信噪比 SNR(dB)", "widget": "NUMBER", "required": true, "min": -10, "max": 90},
            {"key": "modulation", "label": "调制识别类型", "widget": "SELECT", "required": true, "options": ["QPSK", "OFDM", "16QAM", "FM", "LFM线性调频", "未知突发"]},
            {"key": "location", "label": "监测站经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "obs_date", "label": "监测日期", "widget": "DATE", "required": true},
            {"key": "waterfall_img", "label": "频谱瀑布图附件", "widget": "FILE", "required": false},
            {"key": "eval_notes", "label": "底噪与干扰态势评估", "widget": "RICHTEXT", "required": false}
          ],
          "logicRules": []
        }'::jsonb, 1
    ) RETURNING id INTO t_em1;

    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【电磁频谱】异常辐射源信号排查与台账登记表', 'DATASOURCE', v_ds_id, 'form_em_emitter_registry',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "emitter_code", "label": "辐射源信号编号", "widget": "INPUT", "required": true},
            {"key": "band_group", "label": "工作波段", "widget": "SELECT", "required": true, "options": ["VHF海事", "L波段雷达", "S波段雷达", "C波段通信", "X波段导航", "Ku卫星"]},
            {"key": "freq_mhz", "label": "载波频率(MHz)", "widget": "NUMBER", "required": true, "min": 1, "max": 40000},
            {"key": "prf_hz", "label": "脉冲重复频率(Hz)", "widget": "NUMBER", "required": false, "min": 10, "max": 500000},
            {"key": "location", "label": "测向定位经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "threat_level", "label": "干扰/异常等级", "widget": "SELECT", "required": true, "options": ["低风险", "中度干扰", "高危压制"]},
            {"key": "check_status", "label": "排查处置状态", "widget": "SELECT", "required": true, "options": ["待核实", "定位排查中", "已确认为合法台站", "已清除干扰"]},
            {"key": "found_date", "label": "发现日期", "widget": "DATE", "required": true}
          ],
          "logicRules": []
        }'::jsonb, 1
    ) RETURNING id INTO t_em2;

    -- ---------- 3.4 导航视频 (2套) ----------
    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【导航视频】北斗/GNSS 导航增强基站精度巡检表', 'DATASOURCE', v_ds_id, 'form_nav_gnss_inspect',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "station_code", "label": "增强基站编号", "widget": "INPUT", "required": true},
            {"key": "constellations", "label": "在轨支持星座", "widget": "CHECKBOX", "required": true, "options": ["BDS-3", "GPS", "GLONASS", "Galileo"]},
            {"key": "horiz_err_cm", "label": "水平定位误差(cm)", "widget": "NUMBER", "required": true, "min": 0, "max": 500},
            {"key": "vert_err_cm", "label": "高程定位误差(cm)", "widget": "NUMBER", "required": true, "min": 0, "max": 500},
            {"key": "availability_pct", "label": "差分信号可用率(%)", "widget": "NUMBER", "required": true, "min": 0, "max": 100},
            {"key": "location", "label": "基准站经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "alarm_status", "label": "完好性告警状态", "widget": "SELECT", "required": true, "options": ["完好正常", "电离层闪烁预警", "多径干扰", "链路中断"]},
            {"key": "inspect_date", "label": "巡检日期", "widget": "DATE", "required": true}
          ],
          "logicRules": []
        }'::jsonb, 1
    ) RETURNING id INTO t_nav1;

    INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by)
    VALUES (
        '【导航视频】光电/红外航拍与视频巡航采集记录表', 'MANUAL', v_ds_id, 'form_nav_video_patrol',
        '{
          "version": "1.0",
          "layout": {"columns": 2},
          "fields": [
            {"key": "sortie_code", "label": "巡航架次编号", "widget": "INPUT", "required": true},
            {"key": "payload_type", "label": "光电载荷类型", "widget": "SELECT", "required": true, "options": ["可见光变焦", "中波红外热成像", "双光融合吊舱", "多光谱航摄"]},
            {"key": "resolution", "label": "视频分辨率", "widget": "SELECT", "required": true, "options": ["4K UHD", "2K QHD", "1080P FHD", "720P 红外"]},
            {"key": "location", "label": "目标区域中心经纬度", "widget": "GEO_POINT", "required": true},
            {"key": "duration_min", "label": "有效录制时长(分钟)", "widget": "NUMBER", "required": true, "min": 1, "max": 720},
            {"key": "bitrate_mbps", "label": "平均推流码率(Mbps)", "widget": "NUMBER", "required": true, "min": 1, "max": 120},
            {"key": "patrol_date", "label": "采集日期", "widget": "DATE", "required": true},
            {"key": "video_clip", "label": "关键帧/视频切片附件", "widget": "FILE", "required": false},
            {"key": "target_summary", "label": "目标识别与异常事件摘要", "widget": "RICHTEXT", "required": false}
          ],
          "logicRules": []
        }'::jsonb, 1
    ) RETURNING id INTO t_nav2;

    -- ---------- 3.5 创建 8 条专题填报任务 ----------
    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_geo1, '【测绘地理】东湾岛礁一等控制点季度外业复测任务', '[1]'::jsonb, 1, NOW() + INTERVAL '10 day', 'OPEN', 1) RETURNING id INTO k_geo1;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_geo2, '【测绘地理】2026年Q4沿海港区岸线变迁与障碍物核查', '[1]'::jsonb, 1, NOW() + INTERVAL '14 day', 'OPEN', 1) RETURNING id INTO k_geo2;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_met1, '【气象水文】东海/海峡浮标站冷空气过程气象风浪实测', '[1]'::jsonb, 1, NOW() + INTERVAL '5 day', 'OPEN', 1) RETURNING id INTO k_met1;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_met2, '【气象水文】重点航道大潮期潮位与海流剖面专项观测', '[1]'::jsonb, 1, NOW() + INTERVAL '8 day', 'OPEN', 1) RETURNING id INTO k_met2;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_em1, '【电磁频谱】重点海空通道 VHF/UHF/L波段背景电磁普查', '[1]'::jsonb, 1, NOW() + INTERVAL '6 day', 'OPEN', 1) RETURNING id INTO k_em1;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_em2, '【电磁频谱】沿海不明窄带干扰与异常辐射源专项排查', '[1]'::jsonb, 1, NOW() + INTERVAL '12 day', 'OPEN', 1) RETURNING id INTO k_em2;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_nav1, '【导航视频】北斗地基增强基准站厘米级定位精度月度巡检', '[1]'::jsonb, 1, NOW() + INTERVAL '9 day', 'OPEN', 1) RETURNING id INTO k_nav1;

    INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by)
    VALUES (t_nav2, '【导航视频】重点港区无人机双光视频巡航与目标采编', '[1]'::jsonb, 1, NOW() + INTERVAL '7 day', 'OPEN', 1) RETURNING id INTO k_nav2;

    -- ---------- 3.6 跨近 28 天自然分布的 28 条提交审核记录（APPROVED/PENDING_REVIEW/REJECTED） ----------
    INSERT INTO form_submission (task_id, template_id, submit_mode, data_json, audit_status, audit_comment, audited_by, audited_at, submitted_by, submitted_at) VALUES
    -- 测绘地理 (7条)
    (k_geo1, t_geo1, 'ONLINE',  '{"point_code":"GCP-DW-001","coord_sys":"CGCS2000","terrain_type":"海岸岛礁","elevation_m":42.85,"accuracy_cm":1.2,"location":"120.4821,26.8145","survey_date":"2026-10-28","verify_date":"2026-10-29","field_notes":"标志完好，卫星高度角15度以上无遮挡"}', 'APPROVED', '高程闭合差满足一等水准规范，准予入库', 1, NOW() - INTERVAL '25 day', 1, NOW() - INTERVAL '26 day'),
    (k_geo1, t_geo1, 'OFFLINE', '{"point_code":"GCP-DW-002","coord_sys":"CGCS2000","terrain_type":"山地丘陵","elevation_m":186.40,"accuracy_cm":1.6,"location":"120.5190,26.8422","survey_date":"2026-11-02","verify_date":"2026-11-03","field_notes":"离线平板外业采集，点之记影像齐全"}', 'APPROVED', '审核通过', 1, NOW() - INTERVAL '20 day', 1, NOW() - INTERVAL '21 day'),
    (k_geo1, t_geo1, 'ONLINE',  '{"point_code":"GCP-DW-009","coord_sys":"WGS84","terrain_type":"滩涂湿地","elevation_m":3.15,"accuracy_cm":8.9,"location":"120.4412,26.7710","survey_date":"2026-11-12","verify_date":"2026-11-12","field_notes":"滩涂软基存在轻微沉降"}', 'REJECTED', '点位中误差 8.9cm 超出二等控制点限差，请重新静态观测', 1, NOW() - INTERVAL '10 day', 1, NOW() - INTERVAL '11 day'),
    (k_geo1, t_geo1, 'ONLINE',  '{"point_code":"GCP-DW-012","coord_sys":"CGCS2000","terrain_type":"海岸岛礁","elevation_m":64.22,"accuracy_cm":0.9,"location":"120.6015,26.9011","survey_date":"2026-11-21","verify_date":"2026-11-22","field_notes":"RTK 固定解稳定，待内业终审"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '1 day'),
    (k_geo2, t_geo2, 'ONLINE',  '{"map_sheet_no":"G51E004002","feature_type":"人工岸线","location":"120.4910,26.8034","length_m":1420,"height_m":4.5,"verify_result":"岸线变迁需修测","survey_date":"2026-11-05"}', 'APPROVED', '已同步测图更新队列', 1, NOW() - INTERVAL '17 day', 1, NOW() - INTERVAL '18 day'),
    (k_geo2, t_geo2, 'OFFLINE', '{"map_sheet_no":"G51E004003","feature_type":"暗礁浅滩","location":"120.5388,26.7890","length_m":310,"height_m":-6.2,"verify_result":"新增障碍物","survey_date":"2026-11-16"}', 'APPROVED', '已核对多波束扫测成果', 1, NOW() - INTERVAL '6 day', 1, NOW() - INTERVAL '7 day'),
    (k_geo2, t_geo2, 'ONLINE',  '{"map_sheet_no":"G51E005001","feature_type":"桥梁净空","location":"120.4701,26.8612","length_m":880,"height_m":38.5,"verify_result":"图实相符","survey_date":"2026-11-22"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '12 hour'),

    -- 气象水文 (7条)
    (k_met1, t_met1, 'ONLINE',  '{"sea_zone":"东湾近海","station_code":"BUOY-DW-01","obs_date":"2026-10-30","location":"120.6800,26.7200","pressure_hpa":1016.2,"wind_speed_ms":11.4,"wave_height_m":2.3,"visibility_km":12.5,"weather_phenom":["大风","涌浪"],"alert_level":"蓝色预警"}', 'APPROVED', '与自动气象站对比一致', 1, NOW() - INTERVAL '23 day', 1, NOW() - INTERVAL '24 day'),
    (k_met1, t_met1, 'ONLINE',  '{"sea_zone":"台湾海峡北段","station_code":"BUOY-TH-04","obs_date":"2026-11-06","location":"119.9520,25.4180","pressure_hpa":1009.8,"wind_speed_ms":16.8,"wave_height_m":3.7,"visibility_km":6.0,"weather_phenom":["大风","阵雨","涌浪"],"alert_level":"黄色预警"}', 'APPROVED', '数据有效，已入海洋气象库', 1, NOW() - INTERVAL '16 day', 1, NOW() - INTERVAL '17 day'),
    (k_met1, t_met1, 'OFFLINE', '{"sea_zone":"舟山外海","station_code":"BUOY-ZS-09","obs_date":"2026-11-14","location":"122.6150,29.9410","pressure_hpa":1021.5,"wind_speed_ms":7.2,"wave_height_m":1.4,"visibility_km":2.1,"weather_phenom":["海雾"],"alert_level":"蓝色预警"}', 'APPROVED', '审核通过', 1, NOW() - INTERVAL '8 day', 1, NOW() - INTERVAL '9 day'),
    (k_met1, t_met1, 'ONLINE',  '{"sea_zone":"东湾近海","station_code":"BUOY-DW-03","obs_date":"2026-11-22","location":"120.7420,26.6950","pressure_hpa":1018.6,"wind_speed_ms":13.9,"wave_height_m":2.8,"visibility_km":9.5,"weather_phenom":["大风","涌浪"],"alert_level":"黄色预警"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '18 hour'),
    (k_met2, t_met2, 'ONLINE',  '{"tide_station":"三沙验潮站","location":"120.2210,26.9240","tide_height_m":4.65,"current_speed":1.82,"current_dir":"东北(NE)","water_temp_c":21.4,"salinity_psu":31.8,"start_date":"2026-11-04","end_date":"2026-11-05","device_notes":"ADCP 300kHz 剖面完整"}', 'APPROVED', '盐度与流速曲线连续无跳变', 1, NOW() - INTERVAL '18 day', 1, NOW() - INTERVAL '19 day'),
    (k_met2, t_met2, 'OFFLINE', '{"tide_station":"马祖外海潜标","location":"120.0890,26.1530","tide_height_m":5.12,"current_speed":2.45,"current_dir":"西南(SW)","water_temp_c":22.1,"salinity_psu":32.4,"start_date":"2026-11-15","end_date":"2026-11-16","device_notes":"大潮峰值实测"}', 'APPROVED', '审核通过', 1, NOW() - INTERVAL '7 day', 1, NOW() - INTERVAL '8 day'),
    (k_met2, t_met2, 'ONLINE',  '{"tide_station":"东湾主航道浮标","location":"120.5110,26.8010","tide_height_m":3.88,"current_speed":1.35,"current_dir":"东南(SE)","water_temp_c":19.8,"salinity_psu":30.9,"start_date":"2026-11-21","end_date":"2026-11-22","device_notes":"待核对传感器零漂"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '10 hour'),

    -- 电磁频谱 (7条)
    (k_em1, t_em1, 'ONLINE',  '{"monitor_site":"东湾1号固定监测站","band_name":"VHF甚高频","center_freq":156.8,"bandwidth_khz":25,"field_strength":68.4,"snr_db":32.5,"modulation":"FM","location":"120.4610,26.8320","obs_date":"2026-11-01","eval_notes":"海事16频道底噪正常，无同频阻塞"}', 'APPROVED', '频谱特征完整，准予归档', 1, NOW() - INTERVAL '21 day', 1, NOW() - INTERVAL '22 day'),
    (k_em1, t_em1, 'ONLINE',  '{"monitor_site":"平潭移动监测车02","band_name":"L波段","center_freq":1268.52,"bandwidth_khz":20460,"field_strength":54.1,"snr_db":18.6,"modulation":"QPSK","location":"119.7910,25.5020","obs_date":"2026-11-09","eval_notes":"导航频段存在轻微带外杂散"}', 'APPROVED', '已关联导航基站巡检台账', 1, NOW() - INTERVAL '13 day', 1, NOW() - INTERVAL '14 day'),
    (k_em1, t_em1, 'OFFLINE', '{"monitor_site":"舟山高点频谱站","band_name":"X波段","center_freq":9410.0,"bandwidth_khz":4000,"field_strength":82.3,"snr_db":41.0,"modulation":"LFM线性调频","location":"122.2140,29.9850","obs_date":"2026-11-18","eval_notes":"港区航海雷达主瓣扫描信号"}', 'APPROVED', '审核通过', 1, NOW() - INTERVAL '4 day', 1, NOW() - INTERVAL '5 day'),
    (k_em1, t_em1, 'ONLINE',  '{"monitor_site":"东湾2号便携站","band_name":"UHF特高频","center_freq":433.92,"bandwidth_khz":500,"field_strength":95.2,"snr_db":44.8,"modulation":"未知突发","location":"120.4950,26.8190","obs_date":"2026-11-22","eval_notes":"发现周期性突发窄带强信号，待研判"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '6 hour'),
    (k_em2, t_em2, 'ONLINE',  '{"emitter_code":"EM-2026-104","band_group":"VHF海事","freq_mhz":156.45,"prf_hz":1200,"location":"120.4830,26.7980","threat_level":"中度干扰","check_status":"已清除干扰","found_date":"2026-11-07"}', 'APPROVED', '渔船违规大功率电台已闭环处置', 1, NOW() - INTERVAL '15 day', 1, NOW() - INTERVAL '16 day'),
    (k_em2, t_em2, 'OFFLINE', '{"emitter_code":"EM-2026-112","band_group":"L波段雷达","freq_mhz":1315.0,"prf_hz":850,"location":"120.5620,26.8710","threat_level":"低风险","check_status":"已确认为合法台站","found_date":"2026-11-13"}', 'REJECTED', '缺少交会测向误差椭圆参数，请补充后重提', 1, NOW() - INTERVAL '9 day', 1, NOW() - INTERVAL '10 day'),
    (k_em2, t_em2, 'ONLINE',  '{"emitter_code":"EM-2026-119","band_group":"X波段导航","freq_mhz":9375.0,"prf_hz":2400,"location":"120.6140,26.7420","threat_level":"高危压制","check_status":"定位排查中","found_date":"2026-11-22"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '4 hour'),

    -- 导航视频 (7条)
    (k_nav1, t_nav1, 'ONLINE',  '{"station_code":"BDS-CORS-01","constellations":["BDS-3","GPS","Galileo"],"horiz_err_cm":1.4,"vert_err_cm":2.6,"availability_pct":99.96,"location":"120.4780,26.8260","alarm_status":"完好正常","inspect_date":"2026-11-03"}', 'APPROVED', '差分播发稳定，精度优良', 1, NOW() - INTERVAL '19 day', 1, NOW() - INTERVAL '20 day'),
    (k_nav1, t_nav1, 'ONLINE',  '{"station_code":"BDS-CORS-04","constellations":["BDS-3","GPS","GLONASS"],"horiz_err_cm":2.1,"vert_err_cm":3.8,"availability_pct":99.82,"location":"119.8420,25.5610","alarm_status":"电离层闪烁预警","inspect_date":"2026-11-11"}', 'APPROVED', '已记录电离层扰动时段', 1, NOW() - INTERVAL '11 day', 1, NOW() - INTERVAL '12 day'),
    (k_nav1, t_nav1, 'OFFLINE', '{"station_code":"BDS-CORS-07","constellations":["BDS-3"],"horiz_err_cm":18.5,"vert_err_cm":26.2,"availability_pct":91.4,"location":"122.1920,29.9640","alarm_status":"多径干扰","inspect_date":"2026-11-17"}', 'REJECTED', '可用率低于 95% 阈值，请附天线周边遮挡排查照片', 1, NOW() - INTERVAL '5 day', 1, NOW() - INTERVAL '6 day'),
    (k_nav1, t_nav1, 'ONLINE',  '{"station_code":"BDS-CORS-09","constellations":["BDS-3","GPS","GLONASS","Galileo"],"horiz_err_cm":1.1,"vert_err_cm":2.2,"availability_pct":99.98,"location":"120.5310,26.8540","alarm_status":"完好正常","inspect_date":"2026-11-23"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '2 hour'),
    (k_nav2, t_nav2, 'ONLINE',  '{"sortie_code":"UAV-20261108-01","payload_type":"双光融合吊舱","resolution":"4K UHD","location":"120.5020,26.8110","duration_min":58,"bitrate_mbps":24.5,"patrol_date":"2026-11-08","target_summary":"港区锚地船舶14艘，AIS与视频目标全部对齐"}', 'APPROVED', '视频切片清晰，已入非结构化视频仓', 1, NOW() - INTERVAL '14 day', 1, NOW() - INTERVAL '15 day'),
    (k_nav2, t_nav2, 'OFFLINE', '{"sortie_code":"UAV-20261119-03","payload_type":"中波红外热成像","resolution":"1080P FHD","location":"120.5840,26.7620","duration_min":42,"bitrate_mbps":12.8,"patrol_date":"2026-11-19","target_summary":"夜间航道热成像巡航，发现1处浮标灯故障"}', 'APPROVED', '审核通过并推送运维工单', 1, NOW() - INTERVAL '3 day', 1, NOW() - INTERVAL '4 day'),
    (k_nav2, t_nav2, 'ONLINE',  '{"sortie_code":"UAV-20261123-02","payload_type":"可见光变焦","resolution":"4K UHD","location":"120.4680,26.8490","duration_min":36,"bitrate_mbps":28.0,"patrol_date":"2026-11-23","target_summary":"岸线施工围堰航拍取证，待审核入库"}', 'PENDING_REVIEW', NULL, NULL, NULL, 1, NOW() - INTERVAL '1 hour');

    -- ---------- 3.7 同步写入已通过记录到对应目标业务表（保证数据源预览真实有数据） ----------
    INSERT INTO form_geo_control_points (point_code, coord_sys, terrain_type, elevation_m, accuracy_cm, location, survey_date, verify_date, field_notes) VALUES
    ('GCP-DW-001', 'CGCS2000', '海岸岛礁', 42.85, 1.2, '120.4821,26.8145', '2026-10-28', '2026-10-29', '标志完好，卫星高度角15度以上无遮挡'),
    ('GCP-DW-002', 'CGCS2000', '山地丘陵', 186.40, 1.6, '120.5190,26.8422', '2026-11-02', '2026-11-03', '离线平板外业采集，点之记影像齐全');

    INSERT INTO form_geo_terrain_survey (map_sheet_no, feature_type, location, length_m, height_m, verify_result, survey_date) VALUES
    ('G51E004002', '人工岸线', '120.4910,26.8034', 1420, 4.5, '岸线变迁需修测', '2026-11-05'),
    ('G51E004003', '暗礁浅滩', '120.5388,26.7890', 310, -6.2, '新增障碍物', '2026-11-16');

    INSERT INTO form_meteo_marine_obs (sea_zone, station_code, obs_date, location, pressure_hpa, wind_speed_ms, wave_height_m, visibility_km, weather_phenom, alert_level) VALUES
    ('东湾近海', 'BUOY-DW-01', '2026-10-30', '120.6800,26.7200', 1016.2, 11.4, 2.3, 12.5, '大风,涌浪', '蓝色预警'),
    ('台湾海峡北段', 'BUOY-TH-04', '2026-11-06', '119.9520,25.4180', 1009.8, 16.8, 3.7, 6.0, '大风,阵雨,涌浪', '黄色预警'),
    ('舟山外海', 'BUOY-ZS-09', '2026-11-14', '122.6150,29.9410', 1021.5, 7.2, 1.4, 2.1, '海雾', '蓝色预警');

    INSERT INTO form_hydro_tide_current (tide_station, location, tide_height_m, current_speed, current_dir, water_temp_c, salinity_psu, start_date, end_date, device_notes) VALUES
    ('三沙验潮站', '120.2210,26.9240', 4.65, 1.82, '东北(NE)', 21.4, 31.8, '2026-11-04', '2026-11-05', 'ADCP 300kHz 剖面完整'),
    ('马祖外海潜标', '120.0890,26.1530', 5.12, 2.45, '西南(SW)', 22.1, 32.4, '2026-11-15', '2026-11-16', '大潮峰值实测');

    INSERT INTO form_em_spectrum_monitor (monitor_site, band_name, center_freq, bandwidth_khz, field_strength, snr_db, modulation, location, obs_date, eval_notes) VALUES
    ('东湾1号固定监测站', 'VHF甚高频', 156.8, 25, 68.4, 32.5, 'FM', '120.4610,26.8320', '2026-11-01', '海事16频道底噪正常，无同频阻塞'),
    ('平潭移动监测车02', 'L波段', 1268.52, 20460, 54.1, 18.6, 'QPSK', '119.7910,25.5020', '2026-11-09', '导航频段存在轻微带外杂散'),
    ('舟山高点频谱站', 'X波段', 9410.0, 4000, 82.3, 41.0, 'LFM线性调频', '122.2140,29.9850', '2026-11-18', '港区航海雷达主瓣扫描信号');

    INSERT INTO form_em_emitter_registry (emitter_code, band_group, freq_mhz, prf_hz, location, threat_level, check_status, found_date) VALUES
    ('EM-2026-104', 'VHF海事', 156.45, 1200, '120.4830,26.7980', '中度干扰', '已清除干扰', '2026-11-07');

    INSERT INTO form_nav_gnss_inspect (station_code, constellations, horiz_err_cm, vert_err_cm, availability_pct, location, alarm_status, inspect_date) VALUES
    ('BDS-CORS-01', 'BDS-3,GPS,Galileo', 1.4, 2.6, 99.96, '120.4780,26.8260', '完好正常', '2026-11-03'),
    ('BDS-CORS-04', 'BDS-3,GPS,GLONASS', 2.1, 3.8, 99.82, '119.8420,25.5610', '电离层闪烁预警', '2026-11-11');

    INSERT INTO form_nav_video_patrol (sortie_code, payload_type, resolution, location, duration_min, bitrate_mbps, patrol_date, target_summary) VALUES
    ('UAV-20261108-01', '双光融合吊舱', '4K UHD', '120.5020,26.8110', 58, 24.5, '2026-11-08', '港区锚地船舶14艘，AIS与视频目标全部对齐'),
    ('UAV-20261119-03', '中波红外热成像', '1080P FHD', '120.5840,26.7620', 42, 12.8, '2026-11-19', '夜间航道热成像巡航，发现1处浮标灯故障');

    -- ---------- 3.8 批量导入任务 (6个) 与典型异常明细 (10条) ----------
    INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at)
    VALUES (t_geo1, 'CLASSIFIED', '东湾控制点外业踏勘汇总_2026Q4.xlsx', 'PARTIAL_SUCCESS', 48, 45, 3, 642, 1, NOW() - INTERVAL '16 day') RETURNING id INTO j_id;
    INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES
    (j_id, 12, '{"point_code":"DW012","coord_sys":"CGCS2000","elevation_m":38.2,"accuracy_cm":1.4}', '控制点编号格式不匹配正则 ^GCP-[A-Z0-9-]+$'),
    (j_id, 27, '{"point_code":"GCP-DW-027","coord_sys":"CGCS2000","elevation_m":41.5,"survey_date":"2026-11-06","verify_date":"2026-11-04"}', '跨字段逻辑校验失败：内业复核日期不能早于外业实测日期'),
    (j_id, 41, '{"point_code":"GCP-DW-041","coord_sys":"CGCS2000","elevation_m":6520,"accuracy_cm":1.1}', '实测高程(m) 超出允许值域 [-50, 6000]');

    INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at)
    VALUES (t_met1, 'DIRECT', '东海浮标站气象风浪旬报_11月上旬.xlsx', 'SUCCESS', 120, 120, 0, 915, 1, NOW() - INTERVAL '12 day');

    INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at)
    VALUES (t_met2, 'CLASSIFIED', '重点航道ADCP海流剖面观测包.csv', 'PARTIAL_SUCCESS', 64, 62, 2, 518, 1, NOW() - INTERVAL '9 day') RETURNING id INTO j_id;
    INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES
    (j_id, 19, '{"tide_station":"东湾2号站","tide_height_m":15.8,"salinity_psu":31.5}', '实测潮高(m) 15.8 超出合理区间 [-3, 12]'),
    (j_id, 53, '{"tide_station":"三沙验潮站","salinity_psu":58.2,"water_temp_c":20.1}', '海水盐度(PSU) 58.2 超出允许上限 45');

    INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at)
    VALUES (t_em1, 'CLASSIFIED', '沿海重点频段电磁监测批量数据_11月.xlsx', 'PARTIAL_SUCCESS', 85, 82, 3, 780, 1, NOW() - INTERVAL '6 day') RETURNING id INTO j_id;
    INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES
    (j_id, 8,  '{"monitor_site":"东湾1号站","band_name":"X波段","center_freq":48500,"field_strength":71.2}', '中心频率(MHz) 48500 超出监测上限 40000'),
    (j_id, 34, '{"monitor_site":"平潭移动车","band_name":"L波段","center_freq":1268.52,"location":"119.79"}', '监测站经纬度格式不合法（需为 经度,纬度）'),
    (j_id, 69, '{"monitor_site":"舟山高点站","band_name":"","center_freq":156.8}', '必填项「监测频段分类」不能为空');

    INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at)
    VALUES (t_nav1, 'CLASSIFIED', '北斗增强基准站月度巡检汇总_202611.xlsx', 'PARTIAL_SUCCESS', 32, 30, 2, 412, 1, NOW() - INTERVAL '3 day') RETURNING id INTO j_id;
    INSERT INTO form_import_error (import_job_id, row_no, raw_row_json, error_reason) VALUES
    (j_id, 14, '{"station_code":"BDS-CORS-14","availability_pct":104.5,"horiz_err_cm":1.2}', '差分信号可用率(%) 104.5 超出范围 [0, 100]'),
    (j_id, 29, '{"station_code":"BDS-CORS-29","constellations":[],"horiz_err_cm":2.4}', '必填项「在轨支持星座」至少需勾选 1 项');

    INSERT INTO form_import_job (template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at)
    VALUES (t_nav2, 'DIRECT', '港区无人机双光视频巡航台账_11月第3周.xlsx', 'SUCCESS', 26, 26, 0, 328, 1, NOW() - INTERVAL '1 day');
END $$;
