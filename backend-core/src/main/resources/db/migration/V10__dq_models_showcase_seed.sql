-- V10__dq_models_showcase_seed.sql
-- 丰富【数据质量管理 -> 模型与规则库 -> 质量模型配置】数据条目（全平台 10 套专题质量模型，统一落库真实可用 PostgreSQL 数据源）
DO $$
DECLARE
    v_main_pg   BIGINT;
    v_gh_pg     BIGINT;
    m_geo       BIGINT;
    m_meteo     BIGINT;
    m_em        BIGINT;
    m_nav       BIGINT;
    m_rt        BIGINT;
    m_fusion    BIGINT;
    m_gis       BIGINT;
    m_bi        BIGINT;
    m_general   BIGINT;
BEGIN
    SELECT id INTO v_main_pg FROM ds_datasource WHERE UPPER(ds_type) = 'POSTGRESQL' AND (id = 1 OR LOWER(host) = 'postgres') ORDER BY id ASC LIMIT 1;
    IF v_main_pg IS NULL THEN
        SELECT id INTO v_main_pg FROM ds_datasource WHERE UPPER(ds_type) = 'POSTGRESQL' ORDER BY id ASC LIMIT 1;
    END IF;
    SELECT id INTO v_gh_pg FROM ds_datasource WHERE UPPER(ds_type) = 'POSTGRESQL' AND name LIKE '%过航%' ORDER BY id ASC LIMIT 1;
    IF v_gh_pg IS NULL THEN
        v_gh_pg := v_main_pg;
    END IF;

    -- 1. 补全已有过航专题模型的输出数据源与归档表
    UPDATE dq_model
    SET output_datasource_id = COALESCE(output_datasource_id, v_gh_pg),
        output_table = COALESCE(NULLIF(output_table, ''), 'dq_res_strait_transit'),
        description = CASE
            WHEN COALESCE(description, '') = '' OR description = '检查事件记录的完整性、日期和编号'
            THEN '面向2025年4月23日过航专题档案与时间线补录表，输出完整性、日期合规与编号一致性汇总评分'
            ELSE description
        END
    WHERE name LIKE '%过航专题%';

    -- 2. 补充其余 9 套全平台专题质量模型（幂等：按名称判重）
    SELECT id INTO m_geo FROM dq_model WHERE name = '【测绘地理】控制点与岸线成果质量模型' LIMIT 1;
    IF m_geo IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【测绘地理】控制点与岸线成果质量模型', v_main_pg, 'dq_res_geo_survey',
                '归档岛礁控制点复测、岸线变迁及障碍物核查质量报告，聚焦编码正则、高程值域与经纬度合规性', 1)
        RETURNING id INTO m_geo;
    END IF;

    SELECT id INTO m_meteo FROM dq_model WHERE name = '【气象水文】海洋浮标与潮位观测质量模型' LIMIT 1;
    IF m_meteo IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【气象水文】海洋浮标与潮位观测质量模型', v_main_pg, 'dq_res_meteo_hydro',
                '输出东海/海峡浮标站风浪、气压与重点航道潮位海流剖面的值域校验与完整性质量结果', 1)
        RETURNING id INTO m_meteo;
    END IF;

    SELECT id INTO m_em FROM dq_model WHERE name = '【电磁频谱】频段普查与异常辐射源质量模型' LIMIT 1;
    IF m_em IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【电磁频谱】频段普查与异常辐射源质量模型', v_main_pg, 'dq_res_em_spectrum',
                '归档 VHF/UHF/L/X 波段背景普查及不明干扰源排查的中心频率、场强信噪比与定位坐标质检结果', 1)
        RETURNING id INTO m_em;
    END IF;

    SELECT id INTO m_nav FROM dq_model WHERE name = '【导航视频】北斗增强基准与无人机航拍质量模型' LIMIT 1;
    IF m_nav IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【导航视频】北斗增强基准与无人机航拍质量模型', v_main_pg, 'dq_res_nav_video',
                '输出北斗地基增强站定位精度、差分可用率及重点港区双光无人机巡航台账的唯一性与时效性报告', 1)
        RETURNING id INTO m_nav;
    END IF;

    SELECT id INTO m_rt FROM dq_model WHERE name = '【实时流接入】AIS与轨迹实时流治理质量模型' LIMIT 1;
    IF m_rt IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【实时流接入】AIS与轨迹实时流治理质量模型', v_main_pg, 'dq_res_realtime_stream',
                '面向 Kafka/WebSocket 实时轨迹入库表，归档航速航向范围校验、时间戳延迟与主键去重检测结果', 1)
        RETURNING id INTO m_rt;
    END IF;

    SELECT id INTO m_fusion FROM dq_model WHERE name = '【多源融合】实体对齐与本体映射质量模型' LIMIT 1;
    IF m_fusion IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【多源融合】实体对齐与本体映射质量模型', v_main_pg, 'dq_res_ontology_fusion',
                '输出跨源对象映射外键参照完整性、属性一致性及图谱关联关系置信度质检汇总', 1)
        RETURNING id INTO m_fusion;
    END IF;

    SELECT id INTO m_gis FROM dq_model WHERE name = '【三维态势】GIS要素与标绘资产质量模型' LIMIT 1;
    IF m_gis IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【三维态势】GIS要素与标绘资产质量模型', v_main_pg, 'dq_res_gis_spatial',
                '归档三维标绘（gis_drawing）、GeoJSON 空间边界及坐标投影合法性的质检评分与异常统计', 1)
        RETURNING id INTO m_gis;
    END IF;

    SELECT id INTO m_bi FROM dq_model WHERE name = '【数据服务】门户共享与BI看板指标质量模型' LIMIT 1;
    IF m_bi IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【数据服务】门户共享与BI看板指标质量模型', v_main_pg, 'dq_res_bi_service',
                '面向对外数据服务接口基表及 BI 看板配置表（bi_dashboard），监控字段防漂移与行数基线稳定度', 1)
        RETURNING id INTO m_bi;
    END IF;

    SELECT id INTO m_general FROM dq_model WHERE name = '【综合治理】平台主库全量通用质检归档模型' LIMIT 1;
    IF m_general IS NULL THEN
        INSERT INTO dq_model (name, output_datasource_id, output_table, description, created_by)
        VALUES ('【综合治理】平台主库全量通用质检归档模型', v_main_pg, 'dq_quality_result_export',
                '平台默认通用质量结果归档模型，统一承接常规业务表巡检与临时质量任务的汇总结果落库', 1)
        RETURNING id INTO m_general;
    END IF;

    -- 3. 自动将现有未关联模型的质量方案绑定至对应专题模型
    UPDATE dq_plan SET model_id = m_meteo
    WHERE model_id IS NULL AND (name LIKE '%海洋气象%' OR name LIKE '%水文%');

    UPDATE dq_plan SET model_id = m_em
    WHERE model_id IS NULL AND (name LIKE '%电磁%' OR name LIKE '%频谱%');

    UPDATE dq_plan SET model_id = m_bi
    WHERE model_id IS NULL AND name LIKE '%bi_dashboard%';

    UPDATE dq_plan SET model_id = m_gis
    WHERE model_id IS NULL AND (name LIKE '%gis%' OR name LIKE '%三维%');

    UPDATE dq_plan SET model_id = m_general
    WHERE model_id IS NULL;
END $$;
