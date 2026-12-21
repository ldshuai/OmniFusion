-- Install the topic directories on the platform database after source data has been registered.
BEGIN;
SELECT pg_advisory_xact_lock(hashtext('data_service_topic_catalog'));

CREATE OR REPLACE VIEW topic_catalog_entries AS
WITH templates AS (
    SELECT m.topic, f.id, f.name, f.updated_at
    FROM form_template f
    JOIN (VALUES
        ('测绘地理', 'form_geo_control_points'), ('测绘地理', 'form_geo_terrain_survey'),
        ('气象水文', 'form_meteo_marine_obs'), ('气象水文', 'form_hydro_tide_current'),
        ('气象水文', 'passage_20250423_environment_supplement'),
        ('导航视频', 'form_nav_gnss_inspect'), ('导航视频', 'form_nav_video_patrol'),
        ('电磁频谱', 'form_em_spectrum_monitor'), ('电磁频谱', 'form_em_emitter_registry')
    ) m(topic, target_table) ON f.target_table = m.target_table
), pipelines AS (
    SELECT m.topic, p.id, p.name, p.enabled, p.updated_at
    FROM etl_pipeline p JOIN (VALUES
        ('目标轨迹', '目标轨迹清洗与航速特征汇总'),
        ('气象水文', '2025年4月23日过航专题·区域气象水文整编')
    ) m(topic, name) ON p.name=m.name
)
SELECT topic, '模板-' || id AS entry_id, '填报模板' AS entry_type, name AS title,
       '已登记' AS status, updated_at AS recorded_at FROM templates
UNION ALL
SELECT t.topic, '任务-' || k.id, '填报任务', k.title,
       CASE k.status WHEN 'OPEN' THEN '进行中' WHEN 'ARCHIVED' THEN '已归档' ELSE k.status END, k.created_at
FROM form_task k JOIN templates t ON t.id=k.template_id
UNION ALL
SELECT t.topic, '提交-' || s.id, '填报审核', t.name,
       CASE s.audit_status WHEN 'PENDING_REVIEW' THEN '待审核' WHEN 'APPROVED' THEN '已通过'
            WHEN 'REJECTED' THEN '已驳回' ELSE s.audit_status END, coalesce(s.audited_at,s.submitted_at)
FROM form_submission s JOIN templates t ON t.id=s.template_id
UNION ALL
SELECT topic, '流程-' || id, '整编流程', name, CASE WHEN enabled THEN '已启用' ELSE '已停用' END,
       updated_at FROM pipelines
UNION ALL
SELECT p.topic, '运行-' || i.id, '整编运行', p.name,
       CASE i.status WHEN 'SUCCESS' THEN '已完成' WHEN 'FAILED' THEN '失败' WHEN 'RUNNING' THEN '运行中'
            ELSE i.status END, coalesce(i.finished_at,i.started_at,i.created_at)
FROM task_instance i JOIN pipelines p ON p.id=i.task_id WHERE i.task_type='ETL';

DO $install$
DECLARE
    ds bigint;
    owner_uid bigint;
    topic_row record;
    resource bigint;
    api bigint;
    tag bigint;
    product bigint;
    view_name text;
    cfg jsonb;
    column_names jsonb := '["entry_id","entry_type","title","status","recorded_at"]';
BEGIN
    SELECT id INTO STRICT ds FROM ds_datasource WHERE ds_type='POSTGRESQL' AND database_name=current_database()
        AND name IN ('平台主库','平台主库 (PostgreSQL 示例)');
    SELECT id INTO STRICT owner_uid FROM sys_user WHERE username='admin';
    FOR topic_row IN SELECT * FROM (VALUES
        ('测绘地理','survey'),('气象水文','weather'),('目标轨迹','track'),
        ('导航视频','navigation'),('电磁频谱','spectrum')
    ) topics(topic,code) LOOP
        view_name := 'topic_directory_' || topic_row.code;
        EXECUTE format('CREATE OR REPLACE VIEW %I AS SELECT entry_id,entry_type,title,status,recorded_at
                        FROM topic_catalog_entries WHERE topic=%L', view_name,topic_row.topic);
        SELECT id INTO resource FROM data_resource WHERE datasource_id=ds AND table_name=view_name;
        IF resource IS NULL THEN
            INSERT INTO data_resource(name,resource_type,datasource_id,table_name,description,domain_category,created_by)
            VALUES (topic_row.topic || '资料目录','DB_TABLE',ds,view_name,'来源系统的登记与处理记录',topic_row.topic,owner_uid)
            RETURNING id INTO resource;
        END IF;
        INSERT INTO data_resource_column(resource_id,column_name,cn_name,data_type,ordinal_position,description)
        SELECT resource,c.field,c.label,c.dtype,c.pos,c.description FROM (VALUES
            ('entry_id','条目编号','text',1,'来源记录的类型与编号'),
            ('entry_type','条目类型','text',2,'模板、任务、审核、流程或运行记录'),
            ('title','资料名称','text',3,'来源模板、任务或流程的登记名称'),
            ('status','处理状态','text',4,'来源记录当前状态'),
            ('recorded_at','记录时间','timestamptz',5,'该登记或处理环节的记录时间')
        ) c(field,label,dtype,pos,description) ON CONFLICT(resource_id,column_name) DO NOTHING;
        SELECT id INTO api FROM data_service_api WHERE service_code=view_name AND resource_id=resource;
        IF api IS NULL THEN
            INSERT INTO data_service_api(service_code,name,category,resource_id,http_method,req_params_json,resp_fields_json,
                                         order_by_json,auth_mode,enabled,created_by)
            VALUES (view_name,topic_row.topic || '目录查询',topic_row.topic,resource,'GET',
              '[{"name":"title","field":"title","dataType":"STRING","op":"LIKE","nullable":true},{"name":"entry_type","field":"entry_type","op":"EQ","nullable":true}]',
              column_names,'[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}]',
              'APP_SIGN',true,owner_uid) RETURNING id INTO api;
            INSERT INTO data_service_api_version(service_id,version_no,snapshot_json,change_note,published_by)
            SELECT id,1,to_jsonb(a),'首次发布专题资料目录',owner_uid FROM data_service_api a WHERE id=api;
        END IF;
        SELECT id INTO tag FROM data_tag WHERE dimension='DOMAIN' AND name=topic_row.topic ORDER BY id LIMIT 1;
        IF tag IS NULL THEN
            INSERT INTO data_tag(dimension,name) VALUES ('DOMAIN',topic_row.topic) RETURNING id INTO tag;
        END IF;
        cfg := jsonb_build_object('directoryTopic',topic_row.topic,'directoryServiceId',api);
        SELECT id INTO product FROM data_product
        WHERE product_code=CASE WHEN topic_row.code='weather' THEN 'passage_20250423_environment' ELSE view_name END;
        IF product IS NULL THEN
            IF topic_row.code='weather' THEN RAISE EXCEPTION '需要既有气象水文产品'; END IF;
            INSERT INTO data_product(name,product_code,description,delivery_type,access_policy,status,sla_desc,
                                     service_ids,delivery_cfg,tag_ids,published,created_by,owner_id)
            VALUES (topic_row.topic || '资料目录', view_name, '查询' || topic_row.topic || '专题的资料名称、来源编号、处理状态与记录时间。',
                    'QUERY','APPROVAL','PUBLISHED','随来源记录更新',jsonb_build_array(api),cfg,jsonb_build_array(tag),true,owner_uid,owner_uid);
        ELSE
            IF topic_row.code <> 'weather' AND NOT EXISTS (
                SELECT 1 FROM data_product WHERE id=product AND delivery_cfg @> cfg
            ) THEN RAISE EXCEPTION '产品编码 % 已被占用',view_name; END IF;
            UPDATE data_product SET
                service_ids=CASE WHEN service_ids @> jsonb_build_array(api) THEN service_ids ELSE service_ids || jsonb_build_array(api) END,
                tag_ids=CASE WHEN tag_ids @> jsonb_build_array(tag) THEN tag_ids ELSE tag_ids || jsonb_build_array(tag) END,
                delivery_cfg=coalesce(delivery_cfg,'{}'::jsonb) || cfg, updated_at=now()
            WHERE id=product AND (NOT service_ids @> jsonb_build_array(api) OR NOT tag_ids @> jsonb_build_array(tag)
                                  OR NOT coalesce(delivery_cfg,'{}'::jsonb) @> cfg);
        END IF;
    END LOOP;
END
$install$;
COMMIT;
