-- V9__dq_showcase_trends_and_alerts.sql
-- 无损补充近 14 天多表多规则质检历史报告、预警消息与异常整改样本，驱动质量监控大盘多维趋势图与预警中心
DO $$
DECLARE
    v_rep_cnt   INT;
    v_model_id  BIGINT;
    r_null      BIGINT;
    r_range     BIGINT;
    r_regex     BIGINT;
    r_unique    BIGINT;
    r_fresh     BIGINT;
    r_email     BIGINT;
    p_marine    BIGINT;
    p_em_nav    BIGINT;
    rep_id      BIGINT;
    d_offset    INT;
    v_score     DOUBLE PRECISION;
    v_err_geo   INT;
    v_err_met   INT;
    v_err_em    INT;
    v_err_nav   INT;
    v_err_hyd   INT;
    v_trig      TEXT;
BEGIN
    SELECT COUNT(*) INTO v_rep_cnt FROM dq_report;
    IF v_rep_cnt >= 10 THEN
        RETURN;
    END IF;

    SELECT id INTO v_model_id FROM dq_model ORDER BY id ASC LIMIT 1;
    IF v_model_id IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('多源专题质检结果输出模型', 1, 'dq_quality_result_export', '将多表质检综合评分与异常统计归档至 PostgreSQL 主库', 1)
        RETURNING id INTO v_model_id;
    END IF;

    -- 补充通用且贴合业务的质量规则（避免重复创建）
    SELECT id INTO r_null FROM dq_rule WHERE name = '关键业务字段非空检查' LIMIT 1;
    IF r_null IS NULL THEN
        INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, severity, mostly, description, created_by)
        VALUES ('关键业务字段非空检查', 'NOT_NULL', '{}'::jsonb, 2.0, 'CRITICAL', 0.99, '校验监测站点、坐标及主标识字段不为空', 1)
        RETURNING id INTO r_null;
    END IF;

    SELECT id INTO r_range FROM dq_rule WHERE name = '观测数值合理区间检查' LIMIT 1;
    IF r_range IS NULL THEN
        INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, severity, mostly, description, created_by)
        VALUES ('观测数值合理区间检查', 'RANGE', '{"min": -50, "max": 6000}'::jsonb, 3.0, 'WARN', 0.98, '校验高程、风速、频率等核心实测数值位于物理合理值域内', 1)
        RETURNING id INTO r_range;
    END IF;

    SELECT id INTO r_regex FROM dq_rule WHERE name = '控制点与站点编码正则校验' LIMIT 1;
    IF r_regex IS NULL THEN
        INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, severity, mostly, description, created_by)
        VALUES ('控制点与站点编码正则校验', 'REGEX', '{"pattern": "^[A-Z]{2,5}-[A-Z0-9-]+$"}'::jsonb, 2.5, 'WARN', 0.98, '校验站点/控制点编码符合统一命名规范', 1)
        RETURNING id INTO r_regex;
    END IF;

    SELECT id INTO r_unique FROM dq_rule WHERE name = '主键与监测编码唯一性检查' LIMIT 1;
    IF r_unique IS NULL THEN
        INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, severity, mostly, description, created_by)
        VALUES ('主键与监测编码唯一性检查', 'UNIQUE', '{}'::jsonb, 1.0, 'CRITICAL', 1.0, '防止批量入库产生重复点位或重复监测记录', 1)
        RETURNING id INTO r_unique;
    END IF;

    SELECT id INTO r_fresh FROM dq_rule WHERE name = '采集数据时效性检查' LIMIT 1;
    IF r_fresh IS NULL THEN
        INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, severity, mostly, description, created_by)
        VALUES ('采集数据时效性检查', 'FRESHNESS', '{"maxDelayHours": 72}'::jsonb, 5.0, 'INFO', 0.95, '校验业务表最新采集时间未超过允许延迟窗口', 1)
        RETURNING id INTO r_fresh;
    END IF;

    SELECT id INTO r_email FROM dq_rule WHERE rule_type = 'EMAIL' ORDER BY id ASC LIMIT 1;
    IF r_email IS NULL THEN
        INSERT INTO dq_rule (name, rule_type, config_json, alert_threshold, severity, mostly, description, created_by)
        VALUES ('联络邮箱格式校验', 'EMAIL', '{}'::jsonb, 2.0, 'WARN', 0.99, '校验运维联络邮箱符合标准格式规范', 1)
        RETURNING id INTO r_email;
    END IF;

    -- 新增 2 个跨多表、多规则、带定时调度策略的质量方案
    SELECT id INTO p_marine FROM dq_plan WHERE name = '海洋气象与测绘多表定时巡检方案' LIMIT 1;
    IF p_marine IS NULL THEN
        INSERT INTO dq_plan (name, model_id, items_json, score_threshold, schedule_type, schedule_expr, enabled, created_by)
        VALUES (
            '海洋气象与测绘多表定时巡检方案',
            v_model_id,
            jsonb_build_array(
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_geo_control_points', 'columnName', 'point_code', 'pkColumn', 'id', 'ruleId', r_regex, 'weight', 1.2),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_geo_control_points', 'columnName', 'elevation_m', 'pkColumn', 'id', 'ruleId', r_range, 'weight', 1.0),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_meteo_marine_obs', 'columnName', 'location', 'pkColumn', 'id', 'ruleId', r_null, 'weight', 1.2),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_hydro_tide_current', 'columnName', 'tide_height_m', 'pkColumn', 'id', 'ruleId', r_range, 'weight', 1.0)
            ),
            92.0, 'CRON', '0 0 2 * * ?', TRUE, 1
        ) RETURNING id INTO p_marine;
    END IF;

    SELECT id INTO p_em_nav FROM dq_plan WHERE name = '电磁频谱与北斗导航全量质检方案' LIMIT 1;
    IF p_em_nav IS NULL THEN
        INSERT INTO dq_plan (name, model_id, items_json, score_threshold, schedule_type, schedule_expr, enabled, created_by)
        VALUES (
            '电磁频谱与北斗导航全量质检方案',
            v_model_id,
            jsonb_build_array(
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_em_spectrum_monitor', 'columnName', 'center_freq', 'pkColumn', 'id', 'ruleId', r_range, 'weight', 1.2),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_em_spectrum_monitor', 'columnName', 'monitor_site', 'pkColumn', 'id', 'ruleId', r_null, 'weight', 1.0),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_nav_gnss_inspect', 'columnName', 'station_code', 'pkColumn', 'id', 'ruleId', r_unique, 'weight', 1.2),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_nav_gnss_inspect', 'columnName', 'inspect_date', 'pkColumn', 'id', 'ruleId', r_fresh, 'weight', 0.8)
            ),
            94.0, 'INTERVAL', '6h', TRUE, 1
        ) RETURNING id INTO p_em_nav;
    END IF;

    -- 生成近 13 天多表多规则历史质量报告（共 18 条，覆盖 SCHEDULE / MANUAL / ETL_GATE）
    FOR d_offset IN REVERSE 12..0 LOOP
        v_err_geo := CASE WHEN d_offset IN (11, 7, 3) THEN 5 WHEN d_offset IN (9, 5, 1) THEN 3 ELSE 1 END;
        v_err_met := CASE WHEN d_offset IN (10, 6, 2) THEN 6 WHEN d_offset IN (8, 4) THEN 2 ELSE 1 END;
        v_err_hyd := CASE WHEN d_offset IN (11, 4) THEN 3 ELSE 1 END;
        v_score := ROUND((99.2 - (v_err_geo + v_err_met + v_err_hyd) * 0.85)::numeric, 1);
        v_trig := CASE WHEN d_offset % 3 = 0 THEN 'MANUAL' WHEN d_offset % 4 = 0 THEN 'ETL_GATE' ELSE 'SCHEDULE' END;

        INSERT INTO dq_report (plan_id, total_score, total_rows, error_rows, details_json, executed_at, status, trigger_type, duration_ms)
        VALUES (
            p_marine,
            v_score,
            420 + (12 - d_offset) * 18,
            v_err_geo + v_err_met + v_err_hyd,
            jsonb_build_array(
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_geo_control_points', 'columnName', 'point_code', 'ruleId', r_regex, 'ruleName', '控制点与站点编码正则校验', 'ruleType', 'REGEX', 'totalRows', 140, 'errorRows', v_err_geo, 'passRate', ROUND(((140 - v_err_geo) * 100.0 / 140)::numeric, 2), 'passed', v_err_geo <= 2),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_meteo_marine_obs', 'columnName', 'location', 'ruleId', r_null, 'ruleName', '关键业务字段非空检查', 'ruleType', 'NOT_NULL', 'totalRows', 160, 'errorRows', v_err_met, 'passRate', ROUND(((160 - v_err_met) * 100.0 / 160)::numeric, 2), 'passed', v_err_met <= 2),
                jsonb_build_object('datasourceId', 1, 'tableName', 'form_hydro_tide_current', 'columnName', 'tide_height_m', 'ruleId', r_range, 'ruleName', '观测数值合理区间检查', 'ruleType', 'RANGE', 'totalRows', 120, 'errorRows', v_err_hyd, 'passRate', ROUND(((120 - v_err_hyd) * 100.0 / 120)::numeric, 2), 'passed', v_err_hyd <= 2)
            ),
            NOW() - (d_offset || ' day')::interval - INTERVAL '3 hour',
            'SUCCESS',
            v_trig,
            145 + (d_offset % 5) * 28
        ) RETURNING id INTO rep_id;

        IF v_score < 92.0 THEN
            INSERT INTO sys_message (user_id, category, level, title, content, ref_type, ref_id, is_read, created_at)
            VALUES (
                1, 'QUALITY_ALERT', 'WARN',
                '数据质量预警: 海洋气象与测绘多表定时巡检方案 (评分 ' || v_score || ')',
                '方案综合评分 ' || v_score || ' 低于告警阈值 92.0；规则[控制点与站点编码正则校验]在表 form_geo_control_points 检出 ' || v_err_geo || ' 行异常；规则[关键业务字段非空检查]在表 form_meteo_marine_obs 检出 ' || v_err_met || ' 行异常',
                'DQ_REPORT', rep_id,
                (d_offset > 6),
                NOW() - (d_offset || ' day')::interval - INTERVAL '3 hour'
            );
        END IF;

        -- 每隔一天同步生成第二套跨表方案（电磁频谱 + 北斗导航）报告
        IF d_offset % 2 = 0 THEN
            v_err_em := CASE WHEN d_offset IN (10, 4, 0) THEN 4 ELSE 1 END;
            v_err_nav := CASE WHEN d_offset IN (8, 2) THEN 3 ELSE 0 END;
            v_score := ROUND((99.4 - (v_err_em + v_err_nav) * 1.15)::numeric, 1);

            INSERT INTO dq_report (plan_id, total_score, total_rows, error_rows, details_json, executed_at, status, trigger_type, duration_ms)
            VALUES (
                p_em_nav,
                v_score,
                310 + (12 - d_offset) * 12,
                v_err_em + v_err_nav,
                jsonb_build_array(
                    jsonb_build_object('datasourceId', 1, 'tableName', 'form_em_spectrum_monitor', 'columnName', 'center_freq', 'ruleId', r_range, 'ruleName', '观测数值合理区间检查', 'ruleType', 'RANGE', 'totalRows', 155, 'errorRows', v_err_em, 'passRate', ROUND(((155 - v_err_em) * 100.0 / 155)::numeric, 2), 'passed', v_err_em <= 2),
                    jsonb_build_object('datasourceId', 1, 'tableName', 'form_nav_gnss_inspect', 'columnName', 'station_code', 'ruleId', r_unique, 'ruleName', '主键与监测编码唯一性检查', 'ruleType', 'UNIQUE', 'totalRows', 95, 'errorRows', v_err_nav, 'passRate', ROUND(((95 - v_err_nav) * 100.0 / 95)::numeric, 2), 'passed', v_err_nav = 0),
                    jsonb_build_object('datasourceId', 1, 'tableName', 'form_nav_gnss_inspect', 'columnName', 'inspect_date', 'ruleId', r_fresh, 'ruleName', '采集数据时效性检查', 'ruleType', 'FRESHNESS', 'totalRows', 95, 'errorRows', 0, 'passRate', 100.0, 'passed', true),
                    jsonb_build_object('datasourceId', 1, 'tableName', 'form_em_spectrum_monitor', 'columnName', 'monitor_site', 'ruleId', r_null, 'ruleName', '关键业务字段非空检查', 'ruleType', 'NOT_NULL', 'totalRows', 155, 'errorRows', CASE WHEN v_err_em > 2 THEN 1 ELSE 0 END, 'passRate', CASE WHEN v_err_em > 2 THEN 99.35 ELSE 100.0 END, 'passed', true)
                ),
                NOW() - (d_offset || ' day')::interval - INTERVAL '1 hour',
                'SUCCESS',
                CASE WHEN d_offset = 0 THEN 'MANUAL' ELSE 'SCHEDULE' END,
                118 + (d_offset % 4) * 22
            ) RETURNING id INTO rep_id;

            IF v_score < 94.0 OR v_err_em >= 4 THEN
                INSERT INTO sys_message (user_id, category, level, title, content, ref_type, ref_id, is_read, created_at)
                VALUES (
                    1, 'QUALITY_ALERT', 'WARN',
                    '数据质量预警: 电磁频谱与北斗导航全量质检方案 (评分 ' || v_score || ')',
                    '规则[观测数值合理区间检查]在表 form_em_spectrum_monitor 触发错误率告警阈值（检出 ' || v_err_em || ' 行超限）；方案综合评分 ' || v_score || ' 分',
                    'DQ_REPORT', rep_id,
                    (d_offset > 5),
                    NOW() - (d_offset || ' day')::interval - INTERVAL '1 hour'
                );
            END IF;
        END IF;
    END LOOP;

    -- 补充少量多表异常整改样本（含待整改与已整改，关联最新报告，支持在线对照整行与整改闭环图）
    SELECT id INTO rep_id FROM dq_report WHERE plan_id = p_marine ORDER BY executed_at DESC LIMIT 1;
    INSERT INTO dq_error_record (report_id, datasource_id, table_name, pk_column, pk_value, rule_id, column_name, bad_value, row_snapshot, fix_status, fixed_value, fixed_by, fixed_at, fix_comment)
    VALUES
        (rep_id, 1, 'form_geo_control_points', 'id', '1', r_regex, 'point_code', 'DW001', '{"id":1,"point_code":"DW001","coord_sys":"CGCS2000","elevation_m":42.85,"location":"120.4821,26.8145"}'::jsonb, 'FIXED', 'GCP-DW-001', 1, NOW() - INTERVAL '1 day', '已按国家一等控制点命名规范回写'),
        (rep_id, 1, 'form_geo_control_points', 'id', '2', r_range, 'elevation_m', '6420.5', '{"id":2,"point_code":"GCP-DW-002","coord_sys":"CGCS2000","elevation_m":6420.5,"location":"120.5190,26.8422"}'::jsonb, 'OPEN', NULL, NULL, NULL, NULL),
        (rep_id, 1, 'form_meteo_marine_obs', 'id', '1', r_null, 'location', 'NULL', '{"id":1,"sea_zone":"东湾近海","station_code":"BUOY-DW-01","wind_speed_ms":11.4,"location":null}'::jsonb, 'FIXED', '120.6800,26.7200', 1, NOW() - INTERVAL '18 hour', '补录浮标站经纬度坐标'),
        (rep_id, 1, 'form_meteo_marine_obs', 'id', '2', r_range, 'wind_speed_ms', '88.6', '{"id":2,"sea_zone":"台湾海峡北段","station_code":"BUOY-TH-04","wind_speed_ms":88.6,"wave_height_m":3.7}'::jsonb, 'OPEN', NULL, NULL, NULL, NULL),
        (rep_id, 1, 'form_hydro_tide_current', 'id', '1', r_range, 'tide_height_m', '14.8', '{"id":1,"tide_station":"三沙验潮站","tide_height_m":14.8,"salinity_psu":31.8}'::jsonb, 'OPEN', NULL, NULL, NULL, NULL);

    SELECT id INTO rep_id FROM dq_report WHERE plan_id = p_em_nav ORDER BY executed_at DESC LIMIT 1;
    INSERT INTO dq_error_record (report_id, datasource_id, table_name, pk_column, pk_value, rule_id, column_name, bad_value, row_snapshot, fix_status, fixed_value, fixed_by, fixed_at, fix_comment)
    VALUES
        (rep_id, 1, 'form_em_spectrum_monitor', 'id', '1', r_range, 'center_freq', '48500.0', '{"id":1,"monitor_site":"东湾1号固定监测站","band_name":"VHF甚高频","center_freq":48500.0}'::jsonb, 'FIXED', '156.8', 1, NOW() - INTERVAL '10 hour', '核对频谱仪记录后修正单位'),
        (rep_id, 1, 'form_em_spectrum_monitor', 'id', '2', r_range, 'center_freq', '42100.0', '{"id":2,"monitor_site":"平潭移动监测车02","band_name":"L波段","center_freq":42100.0}'::jsonb, 'OPEN', NULL, NULL, NULL, NULL),
        (rep_id, 1, 'form_nav_gnss_inspect', 'id', '1', r_unique, 'station_code', 'BDS-CORS-01 (重复)', '{"id":1,"station_code":"BDS-CORS-01","horiz_err_cm":1.4,"availability_pct":99.96}'::jsonb, 'FIXED', 'BDS-CORS-01', 1, NOW() - INTERVAL '6 hour', '去重合并重复上报记录'),
        (rep_id, 1, 'form_nav_gnss_inspect', 'id', '2', r_range, 'availability_pct', '104.2', '{"id":2,"station_code":"BDS-CORS-04","horiz_err_cm":2.1,"availability_pct":104.2}'::jsonb, 'OPEN', NULL, NULL, NULL, NULL);
END $$;
