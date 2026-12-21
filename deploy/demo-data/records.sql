-- 由当前系统已登记的演示记录生成。通过 install.sh 在单个事务中导入。
SET LOCAL search_path=public,pg_catalog;
SET LOCAL standard_conforming_strings=on;
CREATE TABLE passage_20250423_timeline (record_code text, event_date text, title text, summary text);
-- passage_20250423_timeline：4 条
INSERT INTO passage_20250423_timeline (record_code, event_date, title, summary)
SELECT record_code, event_date, title, summary FROM jsonb_populate_recordset(NULL::passage_20250423_timeline, $records$[
{"record_code":"E01","event_date":"2025-04-23","title":"威廉·P·劳伦斯号过航台湾海峡","summary":"威廉·P·劳伦斯号于4月23日通过台湾海峡。"},
{"record_code":"E02","event_date":"2025-04-24","title":"各方就过航发表公开说明","summary":"过航次日，有关方面就本次过航公开作出说明。"},
{"record_code":"E03","event_date":"2025-07-09","title":"威廉·P·劳伦斯号结束部署返港","summary":"该舰结束本次部署，返回珍珠港—希卡姆联合基地。"},
{"record_code":"E04","event_date":"2025-08-08","title":"部署回顾提及台湾海峡过航","summary":"公开的部署回顾提及威廉·P·劳伦斯号在本次部署期间通过台湾海峡。"}
]$records$::jsonb);

CREATE TABLE passage_20250423_environment (record_code text, observation_date text, category text, description text);
-- passage_20250423_environment：6 条
INSERT INTO passage_20250423_environment (record_code, observation_date, category, description)
SELECT record_code, observation_date, category, description FROM jsonb_populate_recordset(NULL::passage_20250423_environment, $records$[
{"record_code":"H01","observation_date":"2025-04-23","category":"海面风","description":"归档时次数量：15"},
{"record_code":"H02","observation_date":"2025-04-23","category":"海平面气压","description":"归档时次数量：15"},
{"record_code":"H03","observation_date":"2025-04-23","category":"海浪","description":"归档时次数量：10"},
{"record_code":"H04","observation_date":"2025-04-23","category":"海表流","description":"归档时次数量：15"},
{"record_code":"H05","observation_date":"2025-04-23","category":"红外云图","description":"归档时次数量：84"},
{"record_code":"H06","observation_date":"2025-04-23","category":"降水","description":"归档时次数量：29"}
]$records$::jsonb);

CREATE TABLE passage_20250423_platforms (record_code text, name text, country text, category text, platform_model text);
-- passage_20250423_platforms：7 条
INSERT INTO passage_20250423_platforms (record_code, name, country, category, platform_model)
SELECT record_code, name, country, category, platform_model FROM jsonb_populate_recordset(NULL::passage_20250423_platforms, $records$[
{"record_code":"155","name":"南京舰","country":"中国","category":"驱逐舰","platform_model":"052D 型"},
{"record_code":"156511","name":"Hainan Island incident - Wikipedia","country":"美国","category":"侦察机","platform_model":"EP‑3 型"},
{"record_code":"41-24485","name":"孟菲斯美女号","country":"美国","category":"轰炸机","platform_model":"B‑17 飞行堡垒"},
{"record_code":"DDG-110","name":"威廉·P·劳伦斯号","country":"美国","category":"驱逐舰","platform_model":"阿利·伯克级"},
{"record_code":"DDG-114","name":"拉尔夫·约翰逊号","country":"美国","category":"驱逐舰","platform_model":"阿利·伯克级"},
{"record_code":"T-AGS-62","name":"鲍迪奇号","country":"美国","category":"海洋测量船","platform_model":"探路者级"},
{"record_code":"ZA298","name":"海王直升机 ZA298","country":"英国","category":"运输直升机","platform_model":"海王"}
]$records$::jsonb);

CREATE TABLE passage_20250423_notes (record_code text NOT NULL, review_date text NOT NULL, title text NOT NULL, note text NOT NULL, PRIMARY KEY (record_code));
-- passage_20250423_notes：1 条
INSERT INTO passage_20250423_notes (record_code, review_date, title, note)
SELECT record_code, review_date, title, note FROM jsonb_populate_recordset(NULL::passage_20250423_notes, $records$[
{"record_code":"N01","review_date":"2025-04-24","title":"事件日期核对","note":"过航日期为2025年4月23日，次日发布公开说明。"}
]$records$::jsonb);

CREATE TABLE passage_20250423_timeline_supplement (record_code text NOT NULL, original_record_code text NOT NULL, event_date date NOT NULL, title text NOT NULL, note text NOT NULL, PRIMARY KEY (record_code));
-- passage_20250423_timeline_supplement：2 条
INSERT INTO passage_20250423_timeline_supplement (record_code, original_record_code, event_date, title, note)
SELECT record_code, original_record_code, event_date, title, note FROM jsonb_populate_recordset(NULL::passage_20250423_timeline_supplement, $records$[
{"record_code":"EV-20250423-03","original_record_code":"E03","event_date":"2025-07-09","title":"威廉·P·劳伦斯号结束部署返港","note":"该舰结束本次部署，返回珍珠港—希卡姆联合基地。"},
{"record_code":"EV-20250423-04","original_record_code":"E04","event_date":"2025-08-08","title":"部署回顾提及台湾海峡过航","note":"公开的部署回顾提及威廉·P·劳伦斯号在本次部署期间通过台湾海峡。"}
]$records$::jsonb);

CREATE TABLE passage_20250423_environment_supplement (record_code text NOT NULL, original_record_code text NOT NULL, observation_date date NOT NULL, category text NOT NULL, note text NOT NULL, PRIMARY KEY (record_code));
-- passage_20250423_environment_supplement：2 条
INSERT INTO passage_20250423_environment_supplement (record_code, original_record_code, observation_date, category, note)
SELECT record_code, original_record_code, observation_date, category, note FROM jsonb_populate_recordset(NULL::passage_20250423_environment_supplement, $records$[
{"record_code":"EN-20250423-03","original_record_code":"H03","observation_date":"2025-04-23","category":"海浪","note":"归档时次数量：10"},
{"record_code":"EN-20250423-04","original_record_code":"H04","observation_date":"2025-04-23","category":"海表流","note":"归档时次数量：15"}
]$records$::jsonb);

CREATE TABLE passage_20250423_platforms_supplement (record_code text NOT NULL, original_record_code text NOT NULL, name text NOT NULL, country text NOT NULL, category text NOT NULL, platform_model text NOT NULL, note text NOT NULL, PRIMARY KEY (record_code));
-- passage_20250423_platforms_supplement：2 条
INSERT INTO passage_20250423_platforms_supplement (record_code, original_record_code, name, country, category, platform_model, note)
SELECT record_code, original_record_code, name, country, category, platform_model, note FROM jsonb_populate_recordset(NULL::passage_20250423_platforms_supplement, $records$[
{"record_code":"PF-20250423-03","original_record_code":"156511","name":"EP‑3E 156511","country":"美国","category":"侦察机","platform_model":"EP‑3 型","note":"按档案编号登记航空器名称、类别与型号。"},
{"record_code":"PF-20250423-04","original_record_code":"41-24485","name":"孟菲斯美女号","country":"美国","category":"轰炸机","platform_model":"B‑17 飞行堡垒","note":"按档案编号登记航空器名称、类别与型号。"}
]$records$::jsonb);

-- 复用目标机启动时生成的主库连接。
DO $$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM ds_datasource WHERE id=1 AND ds_type='POSTGRESQL' AND database_name=current_database()) THEN
        RAISE EXCEPTION '目标库的平台默认数据源不匹配，取消导入';
    END IF;
END $$;
INSERT INTO ds_datasource (id,name,ds_type,host,port,database_name,username,password_enc,extra_props,status,created_by)
SELECT 10003,'2025年4月23日过航专题数据',ds_type,host,port,database_name,username,password_enc,'{}',status,created_by
FROM ds_datasource WHERE id=1;
-- ds_datasource：11 条
INSERT INTO ds_datasource (id, name, ds_type, host, port, database_name, username, extra_props, status, created_at, updated_at, created_by)
SELECT id, name, ds_type, host, port, database_name, username, extra_props, status, created_at, updated_at, created_by FROM jsonb_populate_recordset(NULL::ds_datasource, $records$[
{"id":10004,"name":"PostgreSQL","ds_type":"POSTGRESQL","host":"postgresql","port":5432,"database_name":"demo_business","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.781578+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10005,"name":"MySQL","ds_type":"MYSQL","host":"mysql","port":3306,"database_name":"demo_business","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.791782+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10006,"name":"Oracle","ds_type":"ORACLE","host":"oracle","port":1521,"database_name":"DEMO_PDB","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.795387+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10007,"name":"达梦 DM8","ds_type":"DAMENG","host":"dameng","port":5236,"database_name":"DEMO","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.798599+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10008,"name":"Apache Hive","ds_type":"HIVE","host":"hive","port":10000,"database_name":"demo_warehouse","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.801711+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10009,"name":"Apache Iceberg","ds_type":"ICEBERG","host":"iceberg","port":8080,"database_name":"iceberg/demo_lake","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.804648+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10010,"name":"Trino","ds_type":"TRINO","host":"trino","port":8080,"database_name":"hive/demo_warehouse","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.807899+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10011,"name":"Elasticsearch","ds_type":"ES","host":"elasticsearch","port":9200,"database_name":"demo_documents","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.811225+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10012,"name":"Apache Kafka","ds_type":"KAFKA","host":"kafka","port":9092,"database_name":"demo-sensor-events","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.814533+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10013,"name":"RabbitMQ","ds_type":"RABBITMQ","host":"rabbitmq","port":5672,"database_name":"demo-event-queue","username":"demo_reader","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.818062+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1},
{"id":10014,"name":"WebSocket","ds_type":"WEBSOCKET","host":"wss://websocket/ws/demo-feed","port":null,"database_name":"","username":"","extra_props":{"description":"仅用于数据源管理展示；模拟连接配置，未部署对应组件，未进行连接测试。","displayOnly":true,"mockConnection":true},"status":1,"created_at":"2026-11-23T11:31:07.821981+00:00","updated_at":"2026-11-23T11:32:41.926146+00:00","created_by":1}
]$records$::jsonb);

-- ds_file_resource：20 条
INSERT INTO ds_file_resource (id, name, file_type, mime_type, size_bytes, bucket, object_key, folder_path, meta_json, created_by, created_at, archive_root)
SELECT id, name, file_type, mime_type, size_bytes, bucket, object_key, folder_path, meta_json, created_by, created_at, archive_root FROM jsonb_populate_recordset(NULL::ds_file_resource, $records$[
{"id":10002,"name":"过航事件时间线.csv","file_type":"CSV","mime_type":"text/csv","size_bytes":541,"bucket":"datacollect-files","object_key":"offline-demo/v1/2/过航事件时间线.csv","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T10:58:56.464867+00:00","archive_root":null},
{"id":10003,"name":"区域气象水文档案目录.csv","file_type":"CSV","mime_type":"text/csv","size_bytes":354,"bucket":"datacollect-files","object_key":"offline-demo/v1/3/区域气象水文档案目录.csv","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T10:58:56.947141+00:00","archive_root":null},
{"id":10004,"name":"过航专题资料说明.txt","file_type":"DOC","mime_type":"text/plain","size_bytes":517,"bucket":"datacollect-files","object_key":"offline-demo/v1/4/过航专题资料说明.txt","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T10:58:57.188623+00:00","archive_root":null},
{"id":10005,"name":"舰机基本档案.csv","file_type":"CSV","mime_type":"text/csv","size_bytes":462,"bucket":"datacollect-files","object_key":"offline-demo/v1/5/舰机基本档案.csv","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T10:58:57.325321+00:00","archive_root":null},
{"id":10052,"name":"Avocado.glb","file_type":"OTHER","mime_type":"model/gltf-binary","size_bytes":8110040,"bucket":"datacollect-files","object_key":"offline-demo/v1/52/Avocado.glb","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.568593+00:00","archive_root":null},
{"id":10053,"name":"simplestyles.geojson","file_type":"OTHER","mime_type":"application/geo+json","size_bytes":45246,"bucket":"datacollect-files","object_key":"offline-demo/v1/53/simplestyles.geojson","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.659451+00:00","archive_root":null},
{"id":10054,"name":"lines.geojson","file_type":"OTHER","mime_type":"application/geo+json","size_bytes":1804,"bucket":"datacollect-files","object_key":"offline-demo/v1/54/lines.geojson","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.678452+00:00","archive_root":null},
{"id":10055,"name":"polygons.geojson","file_type":"OTHER","mime_type":"application/geo+json","size_bytes":2772,"bucket":"datacollect-files","object_key":"offline-demo/v1/55/polygons.geojson","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.694793+00:00","archive_root":null},
{"id":10056,"name":"Cesium-3DTiles-RequestVolume.zip","file_type":"OTHER","mime_type":"application/zip","size_bytes":2677686,"bucket":"datacollect-files","object_key":"offline-demo/v1/56/Cesium-3DTiles-RequestVolume.zip","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.754991+00:00","archive_root":null},
{"id":10057,"name":"数据来源与使用说明.txt","file_type":"DOC","mime_type":"text/plain","size_bytes":1425,"bucket":"datacollect-files","object_key":"offline-demo/v1/57/数据来源与使用说明.txt","folder_path":"/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.790636+00:00","archive_root":null},
{"id":10058,"name":"README.md","file_type":"DOC","mime_type":"text/markdown","size_bytes":557,"bucket":"datacollect-files","object_key":"offline-demo/v1/58/README.md","folder_path":"/3D Tiles-RequestVolume/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10059,"name":"building.b3dm","file_type":"OTHER","mime_type":"application/octet-stream","size_bytes":3665368,"bucket":"datacollect-files","object_key":"offline-demo/v1/59/building.b3dm","folder_path":"/3D Tiles-RequestVolume/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10060,"name":"ll.b3dm","file_type":"OTHER","mime_type":"application/octet-stream","size_bytes":9700,"bucket":"datacollect-files","object_key":"offline-demo/v1/60/ll.b3dm","folder_path":"/3D Tiles-RequestVolume/city/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10061,"name":"lr.b3dm","file_type":"OTHER","mime_type":"application/octet-stream","size_bytes":9704,"bucket":"datacollect-files","object_key":"offline-demo/v1/61/lr.b3dm","folder_path":"/3D Tiles-RequestVolume/city/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10062,"name":"tileset.json","file_type":"JSON","mime_type":"application/json","size_bytes":1574,"bucket":"datacollect-files","object_key":"offline-demo/v1/62/tileset.json","folder_path":"/3D Tiles-RequestVolume/city/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10063,"name":"ul.b3dm","file_type":"OTHER","mime_type":"application/octet-stream","size_bytes":9684,"bucket":"datacollect-files","object_key":"offline-demo/v1/63/ul.b3dm","folder_path":"/3D Tiles-RequestVolume/city/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10064,"name":"ur.b3dm","file_type":"OTHER","mime_type":"application/octet-stream","size_bytes":9688,"bucket":"datacollect-files","object_key":"offline-demo/v1/64/ur.b3dm","folder_path":"/3D Tiles-RequestVolume/city/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10065,"name":"points.pnts","file_type":"OTHER","mime_type":"application/octet-stream","size_bytes":1875124,"bucket":"datacollect-files","object_key":"offline-demo/v1/65/points.pnts","folder_path":"/3D Tiles-RequestVolume/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10066,"name":"screenshot.gif","file_type":"IMAGE","mime_type":"image/gif","size_bytes":284397,"bucket":"datacollect-files","object_key":"offline-demo/v1/66/screenshot.gif","folder_path":"/3D Tiles-RequestVolume/screenshot/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"},
{"id":10067,"name":"tileset.json","file_type":"JSON","mime_type":"application/json","size_bytes":2303,"bucket":"datacollect-files","object_key":"offline-demo/v1/67/tileset.json","folder_path":"/3D Tiles-RequestVolume/","meta_json":{},"created_by":1,"created_at":"2026-11-23T11:59:45.812328+00:00","archive_root":"/3D Tiles-RequestVolume/"}
]$records$::jsonb);

-- etl_pipeline：4 条
INSERT INTO etl_pipeline (id, name, description, dag_json, schedule_type, schedule_expr, enabled, created_by, created_at, updated_at)
SELECT id, name, description, dag_json, schedule_type, schedule_expr, enabled, created_by, created_at, updated_at FROM jsonb_populate_recordset(NULL::etl_pipeline, $records$[
{"id":10002,"name":"2025年4月23日过航专题·事件时间线整编","description":"将事件时间线归入专题资料表","dag_json":{"edges":[{"id":"e0","source":"input","target":"output","sourcePort":null,"targetPort":null}],"nodes":[{"id":"input","label":"读取事件时间线","params":{"fileId":10002,"delimiter":","},"position":{"x":100.0,"y":100.0},"operatorKey":"csv_input"},{"id":"output","label":"登记事件时间线","params":{"tableName":"passage_20250423_timeline","writeMode":"OVERWRITE","datasourceId":10003},"position":{"x":430.0,"y":100.0},"operatorKey":"table_output"}],"version":"1"},"schedule_type":"MANUAL","schedule_expr":null,"enabled":false,"created_by":1,"created_at":"2026-11-23T10:58:56.486087+00:00","updated_at":"2026-11-23T10:58:56.486087+00:00"},
{"id":10003,"name":"2025年4月23日过航专题·区域气象水文整编","description":"将区域气象水文归入专题资料表","dag_json":{"edges":[{"id":"e0","source":"input","target":"output","sourcePort":null,"targetPort":null}],"nodes":[{"id":"input","label":"读取区域气象水文","params":{"fileId":10003,"delimiter":","},"position":{"x":100.0,"y":100.0},"operatorKey":"csv_input"},{"id":"output","label":"登记区域气象水文","params":{"tableName":"passage_20250423_environment","writeMode":"OVERWRITE","datasourceId":10003},"position":{"x":430.0,"y":100.0},"operatorKey":"table_output"}],"version":"1"},"schedule_type":"MANUAL","schedule_expr":null,"enabled":false,"created_by":1,"created_at":"2026-11-23T10:58:56.957367+00:00","updated_at":"2026-11-23T10:58:56.957367+00:00"},
{"id":10004,"name":"2025年4月23日过航专题·舰机档案整编","description":"将舰机档案归入专题资料表","dag_json":{"edges":[{"id":"e0","source":"input","target":"output","sourcePort":null,"targetPort":null}],"nodes":[{"id":"input","label":"读取舰机档案","params":{"fileId":10005,"delimiter":","},"position":{"x":100.0,"y":100.0},"operatorKey":"csv_input"},{"id":"output","label":"登记舰机档案","params":{"tableName":"passage_20250423_platforms","writeMode":"OVERWRITE","datasourceId":10003},"position":{"x":430.0,"y":100.0},"operatorKey":"table_output"}],"version":"1"},"schedule_type":"MANUAL","schedule_expr":null,"enabled":false,"created_by":1,"created_at":"2026-11-23T10:58:57.338721+00:00","updated_at":"2026-11-23T10:58:57.338721+00:00"},
{"id":10005,"name":"目标轨迹清洗与航速特征汇总","description":"从平台主库读取目标时空轨迹表，经冗余列裁剪、目标类别拆分、航速换算、等级分级、观测时段划分、多维聚合与排序后写入目标汇总表","dag_json":{"edges":[{"id":"e1","source":"n1","target":"n2","sourcePort":"out","targetPort":"in"},{"id":"e2","source":"n2","target":"n3","sourcePort":"out","targetPort":"in"},{"id":"e3","source":"n3","target":"n4","sourcePort":"out","targetPort":"in"},{"id":"e4","source":"n4","target":"n5","sourcePort":"out","targetPort":"in"},{"id":"e5","source":"n5","target":"n6","sourcePort":"out","targetPort":"in"},{"id":"e6","source":"n6","target":"n7","sourcePort":"out","targetPort":"in"},{"id":"e7","source":"n7","target":"n8","sourcePort":"out","targetPort":"in"},{"id":"e8","source":"n8","target":"n9","sourcePort":"out","targetPort":"in"}],"nodes":[{"id":"n1","label":"表输入: 目标时空轨迹","params":{"tableName":"ont_object_track","whereClause":"speed IS NOT NULL AND speed > 0","datasourceId":1},"position":{"x":60.0,"y":140.0},"operatorKey":"table_input"},{"id":"n2","label":"清洗: 移除冗余空间列","params":{"fields":"geom,extra_json"},"position":{"x":310.0,"y":140.0},"operatorKey":"clean_drop_col"},{"id":"n3","label":"拆分: 目标类别前缀","params":{"field":"pk_value","index":1,"delimiter":"-","targetField":"target_kind"},"position":{"x":560.0,"y":140.0},"operatorKey":"clean_split"},{"id":"n4","label":"计算: 航速换算(km/h)","params":{"expr":"ROUND(CAST(speed AS DOUBLE) * 1.852, 2)","targetField":"speed_kmh"},"position":{"x":810.0,"y":140.0},"operatorKey":"num_expr"},{"id":"n5","label":"转换: 航速等级分级","params":{"elseVal":"'水面常规目标'","thenVal":"'空中高速目标'","whenExpr":"CAST(speed AS DOUBLE) >= 100","targetField":"speed_level"},"position":{"x":1060.0,"y":140.0},"operatorKey":"cond_expr"},{"id":"n6","label":"日期: 观测时段划分","params":{"field":"recorded_at","targetField":"obs_stage"},"position":{"x":1310.0,"y":140.0},"operatorKey":"dt_stage"},{"id":"n7","label":"聚合: 目标时段航速汇总","params":{"groupBy":"pk_value, target_kind, speed_level, obs_stage","aggExprs":"COUNT(*) AS track_points, ROUND(AVG(CAST(speed AS DOUBLE)), 2) AS avg_knots, ROUND(MAX(CAST(speed AS DOUBLE)), 2) AS max_knots, ROUND(AVG(CAST(speed_kmh AS DOUBLE)), 2) AS avg_kmh"},"position":{"x":1560.0,"y":140.0},"operatorKey":"agg_group"},{"id":"n8","label":"排序: 按平均航速降序","params":{"orderBy":"avg_knots DESC, pk_value ASC"},"position":{"x":1810.0,"y":140.0},"operatorKey":"sort"},{"id":"n9","label":"表输出: 轨迹特征汇总表","params":{"tableName":"etl_track_feature_summary","writeMode":"OVERWRITE","datasourceId":1},"position":{"x":2060.0,"y":140.0},"operatorKey":"table_output"}],"version":"1.0"},"schedule_type":"MANUAL","schedule_expr":null,"enabled":false,"created_by":1,"created_at":"2026-11-24T02:30:49.08917+00:00","updated_at":"2026-11-24T02:31:07.628097+00:00"}
]$records$::jsonb);

-- form_template：4 条
INSERT INTO form_template (id, name, mode, datasource_id, target_table, schema_json, created_by, created_at, updated_at)
SELECT id, name, mode, datasource_id, target_table, schema_json, created_by, created_at, updated_at FROM jsonb_populate_recordset(NULL::form_template, $records$[
{"id":10003,"name":"2025年4月23日过航专题·资料补录","mode":"MANUAL","datasource_id":10003,"target_table":"passage_20250423_notes","schema_json":{"fields":[{"key":"record_code","type":"text","label":"资料编号","required":true},{"key":"review_date","type":"text","label":"核对日期","required":true},{"key":"title","type":"text","label":"标题","required":true},{"key":"note","type":"text","label":"核对说明","required":true}]},"created_by":1,"created_at":"2026-11-23T10:58:57.587359+00:00","updated_at":"2026-11-23T10:58:57.587359+00:00"},
{"id":10004,"name":"2025年4月23日过航专题·过航事件资料补录","mode":"DATASOURCE","datasource_id":10003,"target_table":"passage_20250423_timeline_supplement","schema_json":{"fields":[{"key":"record_code","span":1,"label":"补录编号","widget":"INPUT","required":true},{"key":"original_record_code","span":1,"label":"原记录编号","widget":"INPUT","required":true},{"key":"event_date","span":1,"label":"事件日期","widget":"DATE","required":true},{"key":"title","span":1,"label":"事项标题","widget":"INPUT","required":true},{"key":"note","span":2,"label":"补录说明","widget":"TEXTAREA","required":true}],"layout":{"columns":2},"logicRules":[]},"created_by":1,"created_at":"2026-11-23T11:56:30.816915+00:00","updated_at":"2026-11-23T11:56:30.816915+00:00"},
{"id":10005,"name":"2025年4月23日过航专题·区域气象水文资料核对","mode":"DATASOURCE","datasource_id":10003,"target_table":"passage_20250423_environment_supplement","schema_json":{"fields":[{"key":"record_code","span":1,"label":"补录编号","widget":"INPUT","required":true},{"key":"original_record_code","span":1,"label":"原记录编号","widget":"INPUT","required":true},{"key":"observation_date","span":1,"label":"档案日期","widget":"DATE","required":true},{"key":"category","span":1,"label":"资料类别","widget":"INPUT","required":true},{"key":"note","span":2,"label":"核对说明","widget":"TEXTAREA","required":true}],"layout":{"columns":2},"logicRules":[]},"created_by":1,"created_at":"2026-11-23T11:56:31.440724+00:00","updated_at":"2026-11-23T11:56:31.440724+00:00"},
{"id":10006,"name":"2025年4月23日过航专题·舰机档案信息核对","mode":"DATASOURCE","datasource_id":10003,"target_table":"passage_20250423_platforms_supplement","schema_json":{"fields":[{"key":"record_code","span":1,"label":"补录编号","widget":"INPUT","required":true},{"key":"original_record_code","span":1,"label":"原档案编号","widget":"INPUT","required":true},{"key":"name","span":1,"label":"目标名称","widget":"INPUT","required":true},{"key":"country","span":1,"label":"国家","widget":"INPUT","required":true},{"key":"category","span":1,"label":"类别","widget":"INPUT","required":true},{"key":"platform_model","span":1,"label":"舰级或型号","widget":"INPUT","required":true},{"key":"note","span":2,"label":"核对说明","widget":"TEXTAREA","required":true}],"layout":{"columns":2},"logicRules":[]},"created_by":1,"created_at":"2026-11-23T11:56:32.036629+00:00","updated_at":"2026-11-23T11:56:32.036629+00:00"}
]$records$::jsonb);

-- form_task：4 条
INSERT INTO form_task (id, template_id, title, assignee_ids, reviewer_id, deadline, status, created_by, created_at)
SELECT id, template_id, title, assignee_ids, reviewer_id, deadline, status, created_by, created_at FROM jsonb_populate_recordset(NULL::form_task, $records$[
{"id":10002,"template_id":10003,"title":"2025年4月23日过航专题·资料核对","assignee_ids":[1],"reviewer_id":1,"deadline":null,"status":"OPEN","created_by":1,"created_at":"2026-11-23T10:58:57.607535+00:00"},
{"id":10003,"template_id":10004,"title":"2025年4月23日过航专题·过航事件时间线核对","assignee_ids":[1],"reviewer_id":1,"deadline":null,"status":"OPEN","created_by":1,"created_at":"2026-11-23T11:56:30.837042+00:00"},
{"id":10004,"template_id":10005,"title":"2025年4月23日过航专题·区域气象水文档案核对","assignee_ids":[1],"reviewer_id":1,"deadline":null,"status":"OPEN","created_by":1,"created_at":"2026-11-23T11:56:31.450108+00:00"},
{"id":10005,"template_id":10006,"title":"2025年4月23日过航专题·舰机基本档案核对","assignee_ids":[1],"reviewer_id":1,"deadline":null,"status":"OPEN","created_by":1,"created_at":"2026-11-23T11:56:32.044512+00:00"}
]$records$::jsonb);

-- form_import_job：3 条
INSERT INTO form_import_job (id, template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at, task_id, submission_id, source_mode, processed_rows)
SELECT id, template_id, import_mode, file_name, status, total_rows, success_rows, failed_rows, duration_ms, created_by, created_at, task_id, submission_id, source_mode, processed_rows FROM jsonb_populate_recordset(NULL::form_import_job, $records$[
{"id":10002,"template_id":10004,"import_mode":"CLASSIFIED","file_name":"过航事件时间线核对批次.csv","status":"SUCCESS","total_rows":2,"success_rows":2,"failed_rows":0,"duration_ms":42,"created_by":1,"created_at":"2026-11-23T11:56:31.124967+00:00","task_id":10003,"submission_id":null,"source_mode":"EXCEL_IMPORT","processed_rows":2},
{"id":10003,"template_id":10005,"import_mode":"CLASSIFIED","file_name":"区域气象水文档案核对批次.csv","status":"SUCCESS","total_rows":2,"success_rows":2,"failed_rows":0,"duration_ms":39,"created_by":1,"created_at":"2026-11-23T11:56:31.721591+00:00","task_id":10004,"submission_id":null,"source_mode":"EXCEL_IMPORT","processed_rows":2},
{"id":10004,"template_id":10006,"import_mode":"CLASSIFIED","file_name":"舰机基本档案核对批次.csv","status":"SUCCESS","total_rows":2,"success_rows":2,"failed_rows":0,"duration_ms":39,"created_by":1,"created_at":"2026-11-23T11:56:32.327183+00:00","task_id":10005,"submission_id":null,"source_mode":"EXCEL_IMPORT","processed_rows":2}
]$records$::jsonb);

-- form_submission：7 条
INSERT INTO form_submission (id, task_id, template_id, submit_mode, data_json, audit_status, audit_comment, audited_by, audited_at, submitted_by, submitted_at, record_count, source_file_name, precheck_error_count, precheck_errors_json, import_job_id)
SELECT id, task_id, template_id, submit_mode, data_json, audit_status, audit_comment, audited_by, audited_at, submitted_by, submitted_at, record_count, source_file_name, precheck_error_count, precheck_errors_json, import_job_id FROM jsonb_populate_recordset(NULL::form_submission, $records$[
{"id":10001,"task_id":10002,"template_id":10003,"submit_mode":"ONLINE","data_json":{"note":"过航日期为2025年4月23日，次日发布公开说明。","title":"事件日期核对","record_code":"N01","review_date":"2025-04-24"},"audit_status":"APPROVED","audit_comment":"日期与资料记录一致","audited_by":1,"audited_at":"2026-11-23T10:58:57.642637+00:00","submitted_by":1,"submitted_at":"2026-11-23T10:58:57.63202+00:00","record_count":1,"source_file_name":"在线单条填报","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null},
{"id":10002,"task_id":10003,"template_id":10004,"submit_mode":"ONLINE","data_json":{"note":"威廉·P·劳伦斯号于4月23日通过台湾海峡。","title":"威廉·P·劳伦斯号过航台湾海峡","event_date":"2025-04-23","record_code":"EV-20250423-01","original_record_code":"E01"},"audit_status":"PENDING_REVIEW","audit_comment":null,"audited_by":null,"audited_at":null,"submitted_by":1,"submitted_at":"2026-11-23T11:56:30.942156+00:00","record_count":1,"source_file_name":"在线单条填报","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null},
{"id":10003,"task_id":10003,"template_id":10004,"submit_mode":"OFFLINE_HTML","data_json":{"note":"过航次日，有关方面就本次过航公开作出说明。","title":"各方就过航发表公开说明","event_date":"2025-04-24","record_code":"EV-20250423-02","original_record_code":"E02"},"audit_status":"PENDING_REVIEW","audit_comment":null,"audited_by":null,"audited_at":null,"submitted_by":1,"submitted_at":"2026-11-23T11:56:31.032845+00:00","record_count":1,"source_file_name":"离线填报数据包.json","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null},
{"id":10004,"task_id":10004,"template_id":10005,"submit_mode":"ONLINE","data_json":{"note":"归档时次数量：15","category":"海面风","record_code":"EN-20250423-01","observation_date":"2025-04-23","original_record_code":"H01"},"audit_status":"PENDING_REVIEW","audit_comment":null,"audited_by":null,"audited_at":null,"submitted_by":1,"submitted_at":"2026-11-23T11:56:31.547661+00:00","record_count":1,"source_file_name":"在线单条填报","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null},
{"id":10005,"task_id":10004,"template_id":10005,"submit_mode":"OFFLINE_HTML","data_json":{"note":"归档时次数量：15","category":"海平面气压","record_code":"EN-20250423-02","observation_date":"2025-04-23","original_record_code":"H02"},"audit_status":"PENDING_REVIEW","audit_comment":null,"audited_by":null,"audited_at":null,"submitted_by":1,"submitted_at":"2026-11-23T11:56:31.632276+00:00","record_count":1,"source_file_name":"离线填报数据包.json","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null},
{"id":10006,"task_id":10005,"template_id":10006,"submit_mode":"ONLINE","data_json":{"name":"威廉·P·劳伦斯号","note":"按舷号登记舰名、舰种与舰级。","country":"美国","category":"驱逐舰","record_code":"PF-20250423-01","platform_model":"阿利·伯克级","original_record_code":"DDG-110"},"audit_status":"PENDING_REVIEW","audit_comment":null,"audited_by":null,"audited_at":null,"submitted_by":1,"submitted_at":"2026-11-23T11:56:32.140271+00:00","record_count":1,"source_file_name":"在线单条填报","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null},
{"id":10007,"task_id":10005,"template_id":10006,"submit_mode":"OFFLINE_HTML","data_json":{"name":"南京舰","note":"按舷号登记舰名、舰种与舰级。","country":"中国","category":"驱逐舰","record_code":"PF-20250423-02","platform_model":"052D 型","original_record_code":"155"},"audit_status":"REJECTED","audit_comment":"请核对后重填","audited_by":1,"audited_at":"2026-11-24T01:59:31.780467+00:00","submitted_by":1,"submitted_at":"2026-11-23T11:56:32.228677+00:00","record_count":1,"source_file_name":"离线填报数据包.json","precheck_error_count":0,"precheck_errors_json":[],"import_job_id":null}
]$records$::jsonb);

-- dq_model：1 条
INSERT INTO dq_model (id, name, output_datasource_id, output_table, description, created_by, created_at)
SELECT id, name, output_datasource_id, output_table, description, created_by, created_at FROM jsonb_populate_recordset(NULL::dq_model, $records$[
{"id":10002,"name":"2025年4月23日过航专题·资料质量","output_datasource_id":10003,"output_table":"dq_res_strait_transit","description":"面向2025年4月23日过航专题档案与时间线补录表，输出完整性、日期合规与编号一致性汇总评分","created_by":1,"created_at":"2026-11-23T10:58:57.760778+00:00"}
]$records$::jsonb);

-- dq_rule：3 条
INSERT INTO dq_rule (id, name, rule_type, config_json, alert_threshold, created_by, created_at, rule_level, severity, mostly, description, updated_at)
SELECT id, name, rule_type, config_json, alert_threshold, created_by, created_at, rule_level, severity, mostly, description, updated_at FROM jsonb_populate_recordset(NULL::dq_rule, $records$[
{"id":10021,"name":"2025年4月23日过航专题·事件标题完整性","rule_type":"NOT_NULL","config_json":{},"alert_threshold":5,"created_by":1,"created_at":"2026-11-23T10:58:57.772026+00:00","rule_level":"COLUMN","severity":"WARN","mostly":1,"description":"","updated_at":"2026-11-23T10:58:57.772026+00:00"},
{"id":10022,"name":"2025年4月23日过航专题·资料编号唯一性","rule_type":"UNIQUE","config_json":{},"alert_threshold":5,"created_by":1,"created_at":"2026-11-23T10:58:57.781962+00:00","rule_level":"COLUMN","severity":"WARN","mostly":1,"description":"","updated_at":"2026-11-23T10:58:57.781962+00:00"},
{"id":10023,"name":"2025年4月23日过航专题·事件日期格式","rule_type":"REGEX","config_json":{"pattern":"^[0-9]{4}-[0-9]{2}-[0-9]{2}$"},"alert_threshold":5,"created_by":1,"created_at":"2026-11-23T10:58:57.791999+00:00","rule_level":"COLUMN","severity":"WARN","mostly":1,"description":"","updated_at":"2026-11-23T10:58:57.791999+00:00"}
]$records$::jsonb);

-- dq_plan：1 条
INSERT INTO dq_plan (id, name, model_id, items_json, score_threshold, schedule_type, schedule_expr, enabled, created_by, created_at, scope_json, sample_limit, alert_channel_ids, description, updated_at)
SELECT id, name, model_id, items_json, score_threshold, schedule_type, schedule_expr, enabled, created_by, created_at, scope_json, sample_limit, alert_channel_ids, description, updated_at FROM jsonb_populate_recordset(NULL::dq_plan, $records$[
{"id":10003,"name":"2025年4月23日过航专题·事件资料检查","model_id":10002,"items_json":[{"ruleId":10021,"pkColumn":"record_code","tableName":"passage_20250423_timeline","columnName":"title","datasourceId":10003},{"ruleId":10022,"pkColumn":"record_code","tableName":"passage_20250423_timeline","columnName":"record_code","datasourceId":10003},{"ruleId":10023,"pkColumn":"record_code","tableName":"passage_20250423_timeline","columnName":"event_date","datasourceId":10003}],"score_threshold":95,"schedule_type":"MANUAL","schedule_expr":null,"enabled":false,"created_by":1,"created_at":"2026-11-23T10:58:57.804127+00:00","scope_json":{},"sample_limit":200,"alert_channel_ids":[],"description":"","updated_at":"2026-11-23T10:58:57.804127+00:00"}
]$records$::jsonb);

-- task_instance：7 条
INSERT INTO task_instance (id, task_type, task_id, trigger_type, parent_inst_id, status, input_rows, output_rows, error_message, started_at, finished_at, created_at)
SELECT id, task_type, task_id, trigger_type, parent_inst_id, status, input_rows, output_rows, error_message, started_at, finished_at, created_at FROM jsonb_populate_recordset(NULL::task_instance, $records$[
{"id":10004,"task_type":"ETL","task_id":10002,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":4,"output_rows":4,"error_message":null,"started_at":"2026-11-23T10:58:56.491903+00:00","finished_at":"2026-11-23T10:58:56.843066+00:00","created_at":"2026-11-23T10:58:56.491903+00:00"},
{"id":10005,"task_type":"ETL","task_id":10003,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":6,"output_rows":6,"error_message":null,"started_at":"2026-11-23T10:58:56.967435+00:00","finished_at":"2026-11-23T10:58:57.086226+00:00","created_at":"2026-11-23T10:58:56.967435+00:00"},
{"id":10006,"task_type":"ETL","task_id":10004,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":7,"output_rows":7,"error_message":null,"started_at":"2026-11-23T10:58:57.345741+00:00","finished_at":"2026-11-23T10:58:57.477342+00:00","created_at":"2026-11-23T10:58:57.345741+00:00"},
{"id":10007,"task_type":"QUALITY","task_id":10003,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":4,"output_rows":0,"error_message":null,"started_at":"2026-11-23T10:58:57.810776+00:00","finished_at":"2026-11-23T10:58:57.854047+00:00","created_at":"2026-11-23T10:58:57.810776+00:00"},
{"id":10015,"task_type":"ETL","task_id":10002,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":4,"output_rows":4,"error_message":null,"started_at":"2026-11-23T11:01:20.100499+00:00","finished_at":"2026-11-23T11:01:20.202144+00:00","created_at":"2026-11-23T11:01:20.100499+00:00"},
{"id":10016,"task_type":"QUALITY","task_id":10003,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":4,"output_rows":0,"error_message":null,"started_at":"2026-11-24T02:01:16.832813+00:00","finished_at":"2026-11-24T02:01:16.877682+00:00","created_at":"2026-11-24T02:01:16.832813+00:00"},
{"id":10019,"task_type":"ETL","task_id":10005,"trigger_type":"MANUAL","parent_inst_id":null,"status":"SUCCESS","input_rows":222,"output_rows":12,"error_message":null,"started_at":"2026-11-24T02:30:49.095651+00:00","finished_at":"2026-11-24T02:30:49.369946+00:00","created_at":"2026-11-24T02:30:49.095651+00:00"}
]$records$::jsonb);

-- task_node_log：17 条
INSERT INTO task_node_log (id, instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, log_text, error_detail, started_at, finished_at)
SELECT id, instance_id, node_id, node_name, operator_key, status, in_rows, out_rows, log_text, error_detail, started_at, finished_at FROM jsonb_populate_recordset(NULL::task_node_log, $records$[
{"id":10006,"instance_id":10004,"node_id":"input","node_name":"读取事件时间线","operator_key":"csv_input","status":"SUCCESS","in_rows":0,"out_rows":4,"log_text":"[csv_input] 开始执行节点: 读取事件时间线\n从 CSV 文件 #2 读取 4 行\n执行完成，输入 0 行，输出 4 行，耗时 17 ms","error_detail":null,"started_at":"2026-11-23T10:58:56.840122+00:00","finished_at":"2026-11-23T10:58:56.840122+00:00"},
{"id":10007,"instance_id":10004,"node_id":"output","node_name":"登记事件时间线","operator_key":"table_output","status":"SUCCESS","in_rows":4,"out_rows":4,"log_text":"[table_output] 开始执行节点: 登记事件时间线\n已写入数据源 #3 表 passage_20250423_timeline（模式: OVERWRITE），共 4 行\n执行完成，输入 4 行，输出 4 行，耗时 71 ms","error_detail":null,"started_at":"2026-11-23T10:58:56.841895+00:00","finished_at":"2026-11-23T10:58:56.841895+00:00"},
{"id":10008,"instance_id":10005,"node_id":"input","node_name":"读取区域气象水文","operator_key":"csv_input","status":"SUCCESS","in_rows":0,"out_rows":6,"log_text":"[csv_input] 开始执行节点: 读取区域气象水文\n从 CSV 文件 #3 读取 6 行\n执行完成，输入 0 行，输出 6 行，耗时 7 ms","error_detail":null,"started_at":"2026-11-23T10:58:57.083649+00:00","finished_at":"2026-11-23T10:58:57.083649+00:00"},
{"id":10009,"instance_id":10005,"node_id":"output","node_name":"登记区域气象水文","operator_key":"table_output","status":"SUCCESS","in_rows":6,"out_rows":6,"log_text":"[table_output] 开始执行节点: 登记区域气象水文\n已写入数据源 #3 表 passage_20250423_environment（模式: OVERWRITE），共 6 行\n执行完成，输入 6 行，输出 6 行，耗时 96 ms","error_detail":null,"started_at":"2026-11-23T10:58:57.085087+00:00","finished_at":"2026-11-23T10:58:57.085087+00:00"},
{"id":10010,"instance_id":10006,"node_id":"input","node_name":"读取舰机档案","operator_key":"csv_input","status":"SUCCESS","in_rows":0,"out_rows":7,"log_text":"[csv_input] 开始执行节点: 读取舰机档案\n从 CSV 文件 #5 读取 7 行\n执行完成，输入 0 行，输出 7 行，耗时 11 ms","error_detail":null,"started_at":"2026-11-23T10:58:57.474714+00:00","finished_at":"2026-11-23T10:58:57.474714+00:00"},
{"id":10011,"instance_id":10006,"node_id":"output","node_name":"登记舰机档案","operator_key":"table_output","status":"SUCCESS","in_rows":7,"out_rows":7,"log_text":"[table_output] 开始执行节点: 登记舰机档案\n已写入数据源 #3 表 passage_20250423_platforms（模式: OVERWRITE），共 7 行\n执行完成，输入 7 行，输出 7 行，耗时 105 ms","error_detail":null,"started_at":"2026-11-23T10:58:57.476177+00:00","finished_at":"2026-11-23T10:58:57.476177+00:00"},
{"id":10033,"instance_id":10015,"node_id":"input","node_name":"读取事件时间线","operator_key":"csv_input","status":"SUCCESS","in_rows":0,"out_rows":4,"log_text":"[csv_input] 开始执行节点: 读取事件时间线\n从 CSV 文件 #2 读取 4 行\n执行完成，输入 0 行，输出 4 行，耗时 9 ms","error_detail":null,"started_at":"2026-11-23T11:01:20.199262+00:00","finished_at":"2026-11-23T11:01:20.199262+00:00"},
{"id":10034,"instance_id":10015,"node_id":"output","node_name":"登记事件时间线","operator_key":"table_output","status":"SUCCESS","in_rows":4,"out_rows":4,"log_text":"[table_output] 开始执行节点: 登记事件时间线\n已写入数据源 #3 表 passage_20250423_timeline（模式: OVERWRITE），共 4 行\n执行完成，输入 4 行，输出 4 行，耗时 73 ms","error_detail":null,"started_at":"2026-11-23T11:01:20.200947+00:00","finished_at":"2026-11-23T11:01:20.200947+00:00"},
{"id":10043,"instance_id":10019,"node_id":"n1","node_name":"表输入: 目标时空轨迹","operator_key":"table_input","status":"SUCCESS","in_rows":0,"out_rows":222,"log_text":"[table_input] 开始执行节点: 表输入: 目标时空轨迹\n从数据源 #1 表 ont_object_track 读取 222 行\n执行完成，输入 0 行，输出 222 行，耗时 91 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.357293+00:00","finished_at":"2026-11-24T02:30:49.357293+00:00"},
{"id":10044,"instance_id":10019,"node_id":"n2","node_name":"清洗: 移除冗余空间列","operator_key":"clean_drop_col","status":"SUCCESS","in_rows":222,"out_rows":222,"log_text":"[clean_drop_col] 开始执行节点: 清洗: 移除冗余空间列\n执行完成，输入 222 行，输出 222 行，耗时 2 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.35896+00:00","finished_at":"2026-11-24T02:30:49.35896+00:00"},
{"id":10045,"instance_id":10019,"node_id":"n3","node_name":"拆分: 目标类别前缀","operator_key":"clean_split","status":"SUCCESS","in_rows":222,"out_rows":222,"log_text":"[clean_split] 开始执行节点: 拆分: 目标类别前缀\n执行完成，输入 222 行，输出 222 行，耗时 3 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.360469+00:00","finished_at":"2026-11-24T02:30:49.360469+00:00"},
{"id":10046,"instance_id":10019,"node_id":"n4","node_name":"计算: 航速换算(km/h)","operator_key":"num_expr","status":"SUCCESS","in_rows":222,"out_rows":222,"log_text":"[num_expr] 开始执行节点: 计算: 航速换算(km/h)\n执行完成，输入 222 行，输出 222 行，耗时 3 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.362124+00:00","finished_at":"2026-11-24T02:30:49.362124+00:00"},
{"id":10047,"instance_id":10019,"node_id":"n5","node_name":"转换: 航速等级分级","operator_key":"cond_expr","status":"SUCCESS","in_rows":222,"out_rows":222,"log_text":"[cond_expr] 开始执行节点: 转换: 航速等级分级\n执行完成，输入 222 行，输出 222 行，耗时 3 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.3641+00:00","finished_at":"2026-11-24T02:30:49.3641+00:00"},
{"id":10048,"instance_id":10019,"node_id":"n6","node_name":"日期: 观测时段划分","operator_key":"dt_stage","status":"SUCCESS","in_rows":222,"out_rows":222,"log_text":"[dt_stage] 开始执行节点: 日期: 观测时段划分\n执行完成，输入 222 行，输出 222 行，耗时 3 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.365558+00:00","finished_at":"2026-11-24T02:30:49.365558+00:00"},
{"id":10049,"instance_id":10019,"node_id":"n7","node_name":"聚合: 目标时段航速汇总","operator_key":"agg_group","status":"SUCCESS","in_rows":222,"out_rows":12,"log_text":"[agg_group] 开始执行节点: 聚合: 目标时段航速汇总\n执行完成，输入 222 行，输出 12 行，耗时 3 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.366639+00:00","finished_at":"2026-11-24T02:30:49.366639+00:00"},
{"id":10050,"instance_id":10019,"node_id":"n8","node_name":"排序: 按平均航速降序","operator_key":"sort","status":"SUCCESS","in_rows":12,"out_rows":12,"log_text":"[sort] 开始执行节点: 排序: 按平均航速降序\n执行完成，输入 12 行，输出 12 行，耗时 2 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.367707+00:00","finished_at":"2026-11-24T02:30:49.367707+00:00"},
{"id":10051,"instance_id":10019,"node_id":"n9","node_name":"表输出: 轨迹特征汇总表","operator_key":"table_output","status":"SUCCESS","in_rows":12,"out_rows":12,"log_text":"[table_output] 开始执行节点: 表输出: 轨迹特征汇总表\n已写入数据源 #1 表 etl_track_feature_summary（模式: OVERWRITE），共 12 行\n执行完成，输入 12 行，输出 12 行，耗时 141 ms","error_detail":null,"started_at":"2026-11-24T02:30:49.368803+00:00","finished_at":"2026-11-24T02:30:49.368803+00:00"}
]$records$::jsonb);

-- dq_report：2 条
INSERT INTO dq_report (id, plan_id, instance_id, total_score, total_rows, error_rows, details_json, executed_at, status, trigger_type, duration_ms)
SELECT id, plan_id, instance_id, total_score, total_rows, error_rows, details_json, executed_at, status, trigger_type, duration_ms FROM jsonb_populate_recordset(NULL::dq_report, $records$[
{"id":10003,"plan_id":10003,"instance_id":10007,"total_score":100,"total_rows":4,"error_rows":0,"details_json":[{"mostly":1.0,"passed":true,"ruleId":10021,"message":"全部通过","passRate":100.0,"ruleName":"2025年4月23日过航专题·事件标题完整性","ruleType":"NOT_NULL","severity":"WARN","errorRate":0.0,"errorRows":0,"ruleLevel":"COLUMN","tableName":"passage_20250423_timeline","totalRows":4,"columnName":"title","datasourceId":10003,"observedValue":0,"sampledErrorRows":0},{"mostly":1.0,"passed":true,"ruleId":10022,"message":"全局唯一校验通过","passRate":100.0,"ruleName":"2025年4月23日过航专题·资料编号唯一性","ruleType":"UNIQUE","severity":"WARN","errorRate":0.0,"errorRows":0,"ruleLevel":"COLUMN","tableName":"passage_20250423_timeline","totalRows":4,"columnName":"record_code","datasourceId":10003,"observedValue":0,"sampledErrorRows":0},{"mostly":1.0,"passed":true,"ruleId":10023,"message":"全部通过","passRate":100.0,"ruleName":"2025年4月23日过航专题·事件日期格式","ruleType":"REGEX","severity":"WARN","errorRate":0.0,"errorRows":0,"ruleLevel":"COLUMN","tableName":"passage_20250423_timeline","totalRows":4,"columnName":"event_date","datasourceId":10003,"observedValue":0,"sampledErrorRows":0}],"executed_at":"2026-11-23T10:58:57.836817+00:00","status":"SUCCESS","trigger_type":"MANUAL","duration_ms":26},
{"id":10004,"plan_id":10003,"instance_id":10016,"total_score":100,"total_rows":4,"error_rows":0,"details_json":[{"mostly":1.0,"passed":true,"ruleId":10021,"message":"全部通过","passRate":100.0,"ruleName":"2025年4月23日过航专题·事件标题完整性","ruleType":"NOT_NULL","severity":"WARN","errorRate":0.0,"errorRows":0,"ruleLevel":"COLUMN","tableName":"passage_20250423_timeline","totalRows":4,"columnName":"title","datasourceId":10003,"observedValue":0,"sampledErrorRows":0},{"mostly":1.0,"passed":true,"ruleId":10022,"message":"全局唯一校验通过","passRate":100.0,"ruleName":"2025年4月23日过航专题·资料编号唯一性","ruleType":"UNIQUE","severity":"WARN","errorRate":0.0,"errorRows":0,"ruleLevel":"COLUMN","tableName":"passage_20250423_timeline","totalRows":4,"columnName":"record_code","datasourceId":10003,"observedValue":0,"sampledErrorRows":0},{"mostly":1.0,"passed":true,"ruleId":10023,"message":"全部通过","passRate":100.0,"ruleName":"2025年4月23日过航专题·事件日期格式","ruleType":"REGEX","severity":"WARN","errorRate":0.0,"errorRows":0,"ruleLevel":"COLUMN","tableName":"passage_20250423_timeline","totalRows":4,"columnName":"event_date","datasourceId":10003,"observedValue":0,"sampledErrorRows":0}],"executed_at":"2026-11-24T02:01:16.868744+00:00","status":"SUCCESS","trigger_type":"MANUAL","duration_ms":39}
]$records$::jsonb);

-- dq_metric_history：10 条
INSERT INTO dq_metric_history (id, report_id, plan_id, datasource_id, table_name, column_name, rule_id, metric_name, metric_value, dist_snapshot_json, recorded_at)
SELECT id, report_id, plan_id, datasource_id, table_name, column_name, rule_id, metric_name, metric_value, dist_snapshot_json, recorded_at FROM jsonb_populate_recordset(NULL::dq_metric_history, $records$[
{"id":10024,"report_id":10003,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"title","rule_id":10021,"metric_name":"ERROR_RATE","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-23T10:58:57.838432+00:00"},
{"id":10025,"report_id":10003,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"title","rule_id":10021,"metric_name":"NULL_RATIO","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-23T10:58:57.840368+00:00"},
{"id":10026,"report_id":10003,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"record_code","rule_id":10022,"metric_name":"ERROR_RATE","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-23T10:58:57.843719+00:00"},
{"id":10027,"report_id":10003,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"event_date","rule_id":10023,"metric_name":"ERROR_RATE","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-23T10:58:57.846603+00:00"},
{"id":10028,"report_id":10003,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":null,"rule_id":10000,"metric_name":"ROW_COUNT","metric_value":4,"dist_snapshot_json":null,"recorded_at":"2026-11-23T10:58:57.850351+00:00"},
{"id":10029,"report_id":10004,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"title","rule_id":10021,"metric_name":"ERROR_RATE","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-24T02:01:16.870621+00:00"},
{"id":10030,"report_id":10004,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"title","rule_id":10021,"metric_name":"NULL_RATIO","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-24T02:01:16.872009+00:00"},
{"id":10031,"report_id":10004,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"record_code","rule_id":10022,"metric_name":"ERROR_RATE","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-24T02:01:16.873329+00:00"},
{"id":10032,"report_id":10004,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":"event_date","rule_id":10023,"metric_name":"ERROR_RATE","metric_value":0,"dist_snapshot_json":null,"recorded_at":"2026-11-24T02:01:16.874549+00:00"},
{"id":10033,"report_id":10004,"plan_id":10003,"datasource_id":10003,"table_name":"passage_20250423_timeline","column_name":null,"rule_id":10000,"metric_name":"ROW_COUNT","metric_value":4,"dist_snapshot_json":null,"recorded_at":"2026-11-24T02:01:16.876201+00:00"}
]$records$::jsonb);

-- data_tag：6 条
INSERT INTO data_tag (id, dimension, name, parent_id)
SELECT id, dimension, name, parent_id FROM jsonb_populate_recordset(NULL::data_tag, $records$[
{"id":10007,"dimension":"DOMAIN","name":"2025年4月23日过航专题","parent_id":null},
{"id":10008,"dimension":"DOMAIN","name":"测绘地理","parent_id":null},
{"id":10009,"dimension":"DOMAIN","name":"气象水文","parent_id":null},
{"id":10010,"dimension":"DOMAIN","name":"目标轨迹","parent_id":null},
{"id":10011,"dimension":"DOMAIN","name":"导航视频","parent_id":null},
{"id":10012,"dimension":"DOMAIN","name":"电磁频谱","parent_id":null}
]$records$::jsonb);

-- data_resource：8 条
INSERT INTO data_resource (id, name, resource_type, datasource_id, table_name, file_id, profile_json, created_by, created_at, display_name, description, domain_category, owner_id, sensitivity, row_count_est, column_count, last_synced_at, updated_at)
SELECT id, name, resource_type, datasource_id, table_name, file_id, profile_json, created_by, created_at, display_name, description, domain_category, owner_id, sensitivity, row_count_est, column_count, last_synced_at, updated_at FROM jsonb_populate_recordset(NULL::data_resource, $records$[
{"id":10002,"name":"2025年4月23日过航专题·事件时间线","resource_type":"DB_TABLE","datasource_id":10003,"table_name":"passage_20250423_timeline","file_id":null,"profile_json":{},"created_by":1,"created_at":"2026-11-23T10:58:57.884692+00:00","display_name":null,"description":"","domain_category":null,"owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-23T10:58:57.884692+00:00"},
{"id":10003,"name":"2025年4月23日过航专题·区域气象水文","resource_type":"DB_TABLE","datasource_id":10003,"table_name":"passage_20250423_environment","file_id":null,"profile_json":{},"created_by":1,"created_at":"2026-11-23T10:58:57.925399+00:00","display_name":null,"description":"","domain_category":null,"owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-23T10:58:57.925399+00:00"},
{"id":10004,"name":"2025年4月23日过航专题·舰机基本档案","resource_type":"DB_TABLE","datasource_id":10003,"table_name":"passage_20250423_platforms","file_id":null,"profile_json":{"columns":[{"type":"TEXT","column":"record_code","nullCount":0,"topValues":[{"cnt":1,"val":"ZA298"},{"cnt":1,"val":"156511"},{"cnt":1,"val":"T-AGS-62"},{"cnt":1,"val":"155"},{"cnt":1,"val":"DDG-114"}],"distinctCount":7},{"type":"TEXT","column":"name","nullCount":0,"topValues":[{"cnt":1,"val":"孟菲斯美女号"},{"cnt":1,"val":"南京舰"},{"cnt":1,"val":"鲍迪奇号"},{"cnt":1,"val":"威廉·P·劳伦斯号"},{"cnt":1,"val":"海王直升机 ZA298"}],"distinctCount":7},{"type":"TEXT","column":"country","nullCount":0,"topValues":[{"cnt":5,"val":"美国"},{"cnt":1,"val":"中国"},{"cnt":1,"val":"英国"}],"distinctCount":3},{"type":"TEXT","column":"category","nullCount":0,"topValues":[{"cnt":3,"val":"驱逐舰"},{"cnt":1,"val":"运输直升机"},{"cnt":1,"val":"轰炸机"},{"cnt":1,"val":"海洋测量船"},{"cnt":1,"val":"侦察机"}],"distinctCount":5},{"type":"TEXT","column":"platform_model","nullCount":0,"topValues":[{"cnt":2,"val":"阿利·伯克级"},{"cnt":1,"val":"海王"},{"cnt":1,"val":"052D 型"},{"cnt":1,"val":"EP‑3 型"},{"cnt":1,"val":"探路者级"}],"distinctCount":6}],"rowCount":7,"tableName":"passage_20250423_platforms","columnCount":5},"created_by":1,"created_at":"2026-11-23T10:58:57.955377+00:00","display_name":null,"description":"","domain_category":null,"owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-23T10:58:57.955377+00:00"},
{"id":10005,"name":"测绘地理资料目录","resource_type":"DB_TABLE","datasource_id":1,"table_name":"topic_directory_survey","file_id":null,"profile_json":{},"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","display_name":null,"description":"来源系统的登记与处理记录","domain_category":"测绘地理","owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10006,"name":"气象水文资料目录","resource_type":"DB_TABLE","datasource_id":1,"table_name":"topic_directory_weather","file_id":null,"profile_json":{},"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","display_name":null,"description":"来源系统的登记与处理记录","domain_category":"气象水文","owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10007,"name":"目标轨迹资料目录","resource_type":"DB_TABLE","datasource_id":1,"table_name":"topic_directory_track","file_id":null,"profile_json":{},"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","display_name":null,"description":"来源系统的登记与处理记录","domain_category":"目标轨迹","owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10008,"name":"导航视频资料目录","resource_type":"DB_TABLE","datasource_id":1,"table_name":"topic_directory_navigation","file_id":null,"profile_json":{},"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","display_name":null,"description":"来源系统的登记与处理记录","domain_category":"导航视频","owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10009,"name":"电磁频谱资料目录","resource_type":"DB_TABLE","datasource_id":1,"table_name":"topic_directory_spectrum","file_id":null,"profile_json":{"columns":[{"type":"TEXT","column":"entry_id","nullCount":0,"topValues":[{"cnt":1,"val":"任务-11"},{"cnt":1,"val":"提交-22"},{"cnt":1,"val":"提交-23"},{"cnt":1,"val":"提交-24"},{"cnt":1,"val":"任务-10"}],"distinctCount":15},{"type":"TEXT","column":"entry_type","nullCount":0,"topValues":[{"cnt":11,"val":"填报审核"},{"cnt":2,"val":"填报任务"},{"cnt":2,"val":"填报模板"}],"distinctCount":3},{"type":"VARCHAR","column":"title","nullCount":0,"topValues":[{"cnt":7,"val":"【电磁频谱】重点频段电磁环境态势监测表"},{"cnt":6,"val":"【电磁频谱】异常辐射源信号排查与台账登记表"},{"cnt":1,"val":"【电磁频谱】沿海不明窄带干扰与异常辐射源专项排查"},{"cnt":1,"val":"【电磁频谱】重点海空通道 VHF/UHF/L波段背景电磁普查"}],"distinctCount":4},{"type":"VARCHAR","column":"status","nullCount":0,"topValues":[{"cnt":6,"val":"待审核"},{"cnt":4,"val":"已通过"},{"cnt":2,"val":"已登记"},{"cnt":2,"val":"进行中"},{"cnt":1,"val":"已驳回"}],"distinctCount":5},{"type":"TIMESTAMPTZ","column":"recorded_at","nullCount":0,"topValues":[{"cnt":4,"val":"2026-11-23 12:10:44.218622+00"},{"cnt":1,"val":"2026-11-10 12:10:44.218622+00"},{"cnt":1,"val":"2026-11-14 12:10:44.218622+00"},{"cnt":1,"val":"2026-11-19 12:10:44.218622+00"},{"cnt":1,"val":"2026-11-08 12:10:44.218622+00"}],"distinctCount":12}],"rowCount":15,"tableName":"topic_directory_spectrum","columnCount":5},"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","display_name":null,"description":"来源系统的登记与处理记录","domain_category":"电磁频谱","owner_id":null,"sensitivity":"L1","row_count_est":0,"column_count":0,"last_synced_at":null,"updated_at":"2026-11-24T07:33:54.94051+00:00"}
]$records$::jsonb);

-- data_resource_column：38 条
INSERT INTO data_resource_column (id, resource_id, column_name, data_type, is_primary_key, nullable, cn_name, description, sensitivity, default_mask_rule, ordinal_position, updated_at)
SELECT id, resource_id, column_name, data_type, is_primary_key, nullable, cn_name, description, sensitivity, default_mask_rule, ordinal_position, updated_at FROM jsonb_populate_recordset(NULL::data_resource_column, $records$[
{"id":10009,"resource_id":10002,"column_name":"record_code","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"record_code","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T00:43:22.862739+00:00"},
{"id":10010,"resource_id":10002,"column_name":"event_date","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"event_date","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T00:43:22.864421+00:00"},
{"id":10011,"resource_id":10002,"column_name":"title","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"title","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T00:43:22.86609+00:00"},
{"id":10012,"resource_id":10002,"column_name":"summary","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"summary","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T00:43:22.867688+00:00"},
{"id":10013,"resource_id":10004,"column_name":"record_code","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"record_code","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T06:47:48.717436+00:00"},
{"id":10014,"resource_id":10004,"column_name":"name","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"name","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T06:47:48.720617+00:00"},
{"id":10015,"resource_id":10004,"column_name":"country","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"country","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T06:47:48.722509+00:00"},
{"id":10016,"resource_id":10004,"column_name":"category","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"category","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T06:47:48.724303+00:00"},
{"id":10017,"resource_id":10004,"column_name":"platform_model","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"platform_model","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":5,"updated_at":"2026-11-24T06:47:48.726125+00:00"},
{"id":10018,"resource_id":10003,"column_name":"record_code","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"record_code","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T07:24:32.318798+00:00"},
{"id":10019,"resource_id":10003,"column_name":"observation_date","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"observation_date","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T07:24:32.321151+00:00"},
{"id":10020,"resource_id":10003,"column_name":"category","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"category","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T07:24:32.322993+00:00"},
{"id":10021,"resource_id":10003,"column_name":"description","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"description","description":"","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T07:24:32.324733+00:00"},
{"id":10022,"resource_id":10005,"column_name":"entry_id","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目编号","description":"来源记录的类型与编号","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10023,"resource_id":10005,"column_name":"entry_type","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目类型","description":"模板、任务、审核、流程或运行记录","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10024,"resource_id":10005,"column_name":"title","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"资料名称","description":"来源模板、任务或流程的登记名称","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10025,"resource_id":10005,"column_name":"status","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"处理状态","description":"来源记录当前状态","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10026,"resource_id":10005,"column_name":"recorded_at","data_type":"timestamptz","is_primary_key":false,"nullable":true,"cn_name":"记录时间","description":"该登记或处理环节的记录时间","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":5,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10027,"resource_id":10006,"column_name":"entry_id","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目编号","description":"来源记录的类型与编号","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10028,"resource_id":10006,"column_name":"entry_type","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目类型","description":"模板、任务、审核、流程或运行记录","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10029,"resource_id":10006,"column_name":"title","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"资料名称","description":"来源模板、任务或流程的登记名称","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10030,"resource_id":10006,"column_name":"status","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"处理状态","description":"来源记录当前状态","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10031,"resource_id":10006,"column_name":"recorded_at","data_type":"timestamptz","is_primary_key":false,"nullable":true,"cn_name":"记录时间","description":"该登记或处理环节的记录时间","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":5,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10032,"resource_id":10007,"column_name":"entry_id","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目编号","description":"来源记录的类型与编号","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10033,"resource_id":10007,"column_name":"entry_type","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目类型","description":"模板、任务、审核、流程或运行记录","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10034,"resource_id":10007,"column_name":"title","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"资料名称","description":"来源模板、任务或流程的登记名称","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10035,"resource_id":10007,"column_name":"status","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"处理状态","description":"来源记录当前状态","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10036,"resource_id":10007,"column_name":"recorded_at","data_type":"timestamptz","is_primary_key":false,"nullable":true,"cn_name":"记录时间","description":"该登记或处理环节的记录时间","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":5,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10037,"resource_id":10008,"column_name":"entry_id","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目编号","description":"来源记录的类型与编号","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10038,"resource_id":10008,"column_name":"entry_type","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目类型","description":"模板、任务、审核、流程或运行记录","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10039,"resource_id":10008,"column_name":"title","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"资料名称","description":"来源模板、任务或流程的登记名称","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10040,"resource_id":10008,"column_name":"status","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"处理状态","description":"来源记录当前状态","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10041,"resource_id":10008,"column_name":"recorded_at","data_type":"timestamptz","is_primary_key":false,"nullable":true,"cn_name":"记录时间","description":"该登记或处理环节的记录时间","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":5,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10042,"resource_id":10009,"column_name":"entry_id","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目编号","description":"来源记录的类型与编号","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":1,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10043,"resource_id":10009,"column_name":"entry_type","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"条目类型","description":"模板、任务、审核、流程或运行记录","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":2,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10044,"resource_id":10009,"column_name":"title","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"资料名称","description":"来源模板、任务或流程的登记名称","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":3,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10045,"resource_id":10009,"column_name":"status","data_type":"text","is_primary_key":false,"nullable":true,"cn_name":"处理状态","description":"来源记录当前状态","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":4,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10046,"resource_id":10009,"column_name":"recorded_at","data_type":"timestamptz","is_primary_key":false,"nullable":true,"cn_name":"记录时间","description":"该登记或处理环节的记录时间","sensitivity":"L1","default_mask_rule":"NONE","ordinal_position":5,"updated_at":"2026-11-24T07:33:54.94051+00:00"}
]$records$::jsonb);

-- data_service_api：8 条
INSERT INTO data_service_api (id, service_code, name, category, resource_id, http_method, headers_json, req_params_json, resp_fields_json, doc_file_id, enabled, created_by, created_at, api_mode, sql_template, order_by_json, masking_json, auth_mode, status, current_version, cache_ttl_sec, timeout_sec, max_page_size, qps_limit, description, updated_at)
SELECT id, service_code, name, category, resource_id, http_method, headers_json, req_params_json, resp_fields_json, doc_file_id, enabled, created_by, created_at, api_mode, sql_template, order_by_json, masking_json, auth_mode, status, current_version, cache_ttl_sec, timeout_sec, max_page_size, qps_limit, description, updated_at FROM jsonb_populate_recordset(NULL::data_service_api, $records$[
{"id":10002,"service_code":"passage_20250423_timeline","name":"2025年4月23日过航专题·事件时间线查询","category":"过航专题","resource_id":10002,"http_method":"GET","headers_json":[],"req_params_json":[],"resp_fields_json":[],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-23T11:00:06.414687+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"按页查询专题档案","updated_at":"2026-11-23T11:00:39.303944+00:00"},
{"id":10003,"service_code":"passage_20250423_environment","name":"2025年4月23日过航专题·区域气象水文查询","category":"过航专题","resource_id":10003,"http_method":"GET","headers_json":[],"req_params_json":[],"resp_fields_json":[],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-23T11:00:06.494352+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"按页查询专题档案","updated_at":"2026-11-23T11:00:39.316025+00:00"},
{"id":10004,"service_code":"passage_20250423_platforms","name":"2025年4月23日过航专题·舰机基本档案查询","category":"过航专题","resource_id":10004,"http_method":"GET","headers_json":[],"req_params_json":[],"resp_fields_json":[],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-23T11:00:06.565948+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"按页查询专题档案","updated_at":"2026-11-23T11:00:39.321084+00:00"},
{"id":10005,"service_code":"topic_directory_survey","name":"测绘地理目录查询","category":"测绘地理","resource_id":10005,"http_method":"GET","headers_json":[],"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"","updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10006,"service_code":"topic_directory_weather","name":"气象水文目录查询","category":"气象水文","resource_id":10006,"http_method":"GET","headers_json":[],"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"","updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10007,"service_code":"topic_directory_track","name":"目标轨迹目录查询","category":"目标轨迹","resource_id":10007,"http_method":"GET","headers_json":[],"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"","updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10008,"service_code":"topic_directory_navigation","name":"导航视频目录查询","category":"导航视频","resource_id":10008,"http_method":"GET","headers_json":[],"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":1,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"","updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10009,"service_code":"topic_directory_spectrum","name":"电磁频谱目录查询","category":"电磁频谱","resource_id":10009,"http_method":"GET","headers_json":[],"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"],"doc_file_id":null,"enabled":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","api_mode":"WIZARD","sql_template":null,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"masking_json":[],"auth_mode":"APP_SIGN","status":"PUBLISHED","current_version":2,"cache_ttl_sec":0,"timeout_sec":30,"max_page_size":1000,"qps_limit":50,"description":"","updated_at":"2026-11-24T09:23:49.399623+00:00"}
]$records$::jsonb);

-- data_service_api_version：9 条
INSERT INTO data_service_api_version (id, service_id, version_no, snapshot_json, change_note, published_by, published_at)
SELECT id, service_id, version_no, snapshot_json, change_note, published_by, published_at FROM jsonb_populate_recordset(NULL::data_service_api_version, $records$[
{"id":10001,"service_id":10002,"version_no":1,"snapshot_json":{"id":10002,"name":"2025年4月23日过航专题·事件时间线查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"过航专题","auth_mode":"SIGNATURE","qps_limit":50,"created_at":"2026-11-23T11:00:06.414+00:00","created_by":1,"updated_at":"2026-11-23T11:00:06.414+00:00","description":"按页查询专题档案","doc_file_id":null,"http_method":"GET","resource_id":10002,"timeout_sec":30,"headers_json":{"null":false,"type":"jsonb","value":"[]"},"masking_json":{"null":false,"type":"jsonb","value":"[]"},"service_code":"passage_20250423_timeline","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":{"null":false,"type":"jsonb","value":"[]"},"current_version":1,"req_params_json":{"null":false,"type":"jsonb","value":"[]"},"resp_fields_json":{"null":false,"type":"jsonb","value":"[]"}},"change_note":"初始发布","published_by":1,"published_at":"2026-11-23T11:00:06.416681+00:00"},
{"id":10002,"service_id":10003,"version_no":1,"snapshot_json":{"id":10003,"name":"2025年4月23日过航专题·区域气象水文查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"过航专题","auth_mode":"SIGNATURE","qps_limit":50,"created_at":"2026-11-23T11:00:06.494+00:00","created_by":1,"updated_at":"2026-11-23T11:00:06.494+00:00","description":"按页查询专题档案","doc_file_id":null,"http_method":"GET","resource_id":10003,"timeout_sec":30,"headers_json":{"null":false,"type":"jsonb","value":"[]"},"masking_json":{"null":false,"type":"jsonb","value":"[]"},"service_code":"passage_20250423_environment","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":{"null":false,"type":"jsonb","value":"[]"},"current_version":1,"req_params_json":{"null":false,"type":"jsonb","value":"[]"},"resp_fields_json":{"null":false,"type":"jsonb","value":"[]"}},"change_note":"初始发布","published_by":1,"published_at":"2026-11-23T11:00:06.496111+00:00"},
{"id":10003,"service_id":10004,"version_no":1,"snapshot_json":{"id":10004,"name":"2025年4月23日过航专题·舰机基本档案查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"过航专题","auth_mode":"SIGNATURE","qps_limit":50,"created_at":"2026-11-23T11:00:06.565+00:00","created_by":1,"updated_at":"2026-11-23T11:00:06.565+00:00","description":"按页查询专题档案","doc_file_id":null,"http_method":"GET","resource_id":10004,"timeout_sec":30,"headers_json":{"null":false,"type":"jsonb","value":"[]"},"masking_json":{"null":false,"type":"jsonb","value":"[]"},"service_code":"passage_20250423_platforms","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":{"null":false,"type":"jsonb","value":"[]"},"current_version":1,"req_params_json":{"null":false,"type":"jsonb","value":"[]"},"resp_fields_json":{"null":false,"type":"jsonb","value":"[]"}},"change_note":"初始发布","published_by":1,"published_at":"2026-11-23T11:00:06.568326+00:00"},
{"id":10004,"service_id":10005,"version_no":1,"snapshot_json":{"id":10005,"name":"测绘地理目录查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"测绘地理","auth_mode":"APP_SIGN","qps_limit":50,"created_at":"2026-11-24T07:33:54.94051+00:00","created_by":1,"updated_at":"2026-11-24T07:33:54.94051+00:00","description":"","doc_file_id":null,"http_method":"GET","resource_id":10005,"timeout_sec":30,"headers_json":[],"masking_json":[],"service_code":"topic_directory_survey","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"current_version":1,"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"]},"change_note":"首次发布专题资料目录","published_by":1,"published_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10005,"service_id":10006,"version_no":1,"snapshot_json":{"id":10006,"name":"气象水文目录查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"气象水文","auth_mode":"APP_SIGN","qps_limit":50,"created_at":"2026-11-24T07:33:54.94051+00:00","created_by":1,"updated_at":"2026-11-24T07:33:54.94051+00:00","description":"","doc_file_id":null,"http_method":"GET","resource_id":10006,"timeout_sec":30,"headers_json":[],"masking_json":[],"service_code":"topic_directory_weather","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"current_version":1,"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"]},"change_note":"首次发布专题资料目录","published_by":1,"published_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10006,"service_id":10007,"version_no":1,"snapshot_json":{"id":10007,"name":"目标轨迹目录查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"目标轨迹","auth_mode":"APP_SIGN","qps_limit":50,"created_at":"2026-11-24T07:33:54.94051+00:00","created_by":1,"updated_at":"2026-11-24T07:33:54.94051+00:00","description":"","doc_file_id":null,"http_method":"GET","resource_id":10007,"timeout_sec":30,"headers_json":[],"masking_json":[],"service_code":"topic_directory_track","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"current_version":1,"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"]},"change_note":"首次发布专题资料目录","published_by":1,"published_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10007,"service_id":10008,"version_no":1,"snapshot_json":{"id":10008,"name":"导航视频目录查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"导航视频","auth_mode":"APP_SIGN","qps_limit":50,"created_at":"2026-11-24T07:33:54.94051+00:00","created_by":1,"updated_at":"2026-11-24T07:33:54.94051+00:00","description":"","doc_file_id":null,"http_method":"GET","resource_id":10008,"timeout_sec":30,"headers_json":[],"masking_json":[],"service_code":"topic_directory_navigation","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"current_version":1,"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"]},"change_note":"首次发布专题资料目录","published_by":1,"published_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10008,"service_id":10009,"version_no":1,"snapshot_json":{"id":10009,"name":"电磁频谱目录查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"电磁频谱","auth_mode":"APP_SIGN","qps_limit":50,"created_at":"2026-11-24T07:33:54.94051+00:00","created_by":1,"updated_at":"2026-11-24T07:33:54.94051+00:00","description":"","doc_file_id":null,"http_method":"GET","resource_id":10009,"timeout_sec":30,"headers_json":[],"masking_json":[],"service_code":"topic_directory_spectrum","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":[{"field":"recorded_at","direction":"DESC"},{"field":"entry_id","direction":"ASC"}],"current_version":1,"req_params_json":[{"op":"LIKE","name":"title","field":"title","dataType":"STRING","nullable":true},{"op":"EQ","name":"entry_type","field":"entry_type","nullable":true}],"resp_fields_json":["entry_id","entry_type","title","status","recorded_at"]},"change_note":"首次发布专题资料目录","published_by":1,"published_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10009,"service_id":10009,"version_no":2,"snapshot_json":{"id":10009,"name":"电磁频谱目录查询","status":"PUBLISHED","enabled":true,"api_mode":"WIZARD","category":"电磁频谱","auth_mode":"APP_SIGN","qps_limit":50,"created_at":"2026-11-24T07:33:54.940+00:00","created_by":1,"updated_at":"2026-11-24T09:23:49.399+00:00","description":"","doc_file_id":null,"http_method":"GET","resource_id":10009,"timeout_sec":30,"headers_json":{"null":false,"type":"jsonb","value":"[]"},"masking_json":{"null":false,"type":"jsonb","value":"[]"},"service_code":"topic_directory_spectrum","sql_template":null,"cache_ttl_sec":0,"max_page_size":1000,"order_by_json":{"null":false,"type":"jsonb","value":"[{\"field\": \"recorded_at\", \"direction\": \"DESC\"}, {\"field\": \"entry_id\", \"direction\": \"ASC\"}]"},"current_version":2,"req_params_json":{"null":false,"type":"jsonb","value":"[{\"op\": \"LIKE\", \"name\": \"title\", \"field\": \"title\", \"dataType\": \"STRING\", \"nullable\": true}, {\"op\": \"EQ\", \"name\": \"entry_type\", \"field\": \"entry_type\", \"nullable\": true}]"},"resp_fields_json":{"null":false,"type":"jsonb","value":"[\"entry_id\", \"entry_type\", \"title\", \"status\", \"recorded_at\"]"}},"change_note":"工作台手动发布","published_by":1,"published_at":"2026-11-24T09:23:49.408304+00:00"}
]$records$::jsonb);

-- data_product：7 条
INSERT INTO data_product (id, name, description, delivery_type, service_ids, delivery_cfg, tag_ids, published, created_by, created_at, product_code, access_policy, status, owner_id, sla_desc, view_count, subscribe_count, updated_at)
SELECT id, name, description, delivery_type, service_ids, delivery_cfg, tag_ids, published, created_by, created_at, product_code, access_policy, status, owner_id, sla_desc, view_count, subscribe_count, updated_at FROM jsonb_populate_recordset(NULL::data_product, $records$[
{"id":10004,"name":"2025年4月23日过航专题·事件时间线","description":"事件时间线查询与预览","delivery_type":"QUERY","service_ids":[10002],"delivery_cfg":{"resourceId":10002},"tag_ids":[10007],"published":true,"created_by":1,"created_at":"2026-11-23T10:58:57.918533+00:00","product_code":"passage_20250423_timeline","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"历史归档","view_count":5,"subscribe_count":0,"updated_at":"2026-11-23T11:00:06.42288+00:00"},
{"id":10005,"name":"2025年4月23日过航专题·区域气象水文","description":"区域气象水文查询与预览","delivery_type":"QUERY","service_ids":[10003,10006],"delivery_cfg":{"resourceId":10003,"directoryTopic":"气象水文","directoryServiceId":10006},"tag_ids":[10007,10009],"published":true,"created_by":1,"created_at":"2026-11-23T10:58:57.948489+00:00","product_code":"passage_20250423_environment","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"历史归档","view_count":7,"subscribe_count":0,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10006,"name":"2025年4月23日过航专题·舰机基本档案","description":"舰机基本档案查询与预览","delivery_type":"QUERY","service_ids":[10004],"delivery_cfg":{"resourceId":10004},"tag_ids":[10007],"published":true,"created_by":1,"created_at":"2026-11-23T10:58:57.980921+00:00","product_code":"passage_20250423_platforms","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"历史归档","view_count":11,"subscribe_count":0,"updated_at":"2026-11-23T11:00:06.573599+00:00"},
{"id":10007,"name":"测绘地理资料目录","description":"查询测绘地理专题的资料名称、来源编号、处理状态与记录时间。","delivery_type":"QUERY","service_ids":[10005],"delivery_cfg":{"directoryTopic":"测绘地理","directoryServiceId":10005},"tag_ids":[10008],"published":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","product_code":"topic_directory_survey","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"随来源记录更新","view_count":0,"subscribe_count":0,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10008,"name":"目标轨迹资料目录","description":"查询目标轨迹专题的资料名称、来源编号、处理状态与记录时间。","delivery_type":"QUERY","service_ids":[10007],"delivery_cfg":{"directoryTopic":"目标轨迹","directoryServiceId":10007},"tag_ids":[10010],"published":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","product_code":"topic_directory_track","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"随来源记录更新","view_count":5,"subscribe_count":0,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10009,"name":"导航视频资料目录","description":"查询导航视频专题的资料名称、来源编号、处理状态与记录时间。","delivery_type":"QUERY","service_ids":[10008],"delivery_cfg":{"directoryTopic":"导航视频","directoryServiceId":10008},"tag_ids":[10011],"published":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","product_code":"topic_directory_navigation","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"随来源记录更新","view_count":4,"subscribe_count":0,"updated_at":"2026-11-24T07:33:54.94051+00:00"},
{"id":10010,"name":"电磁频谱资料目录","description":"查询电磁频谱专题的资料名称、来源编号、处理状态与记录时间。","delivery_type":"QUERY","service_ids":[10009],"delivery_cfg":{"directoryTopic":"电磁频谱","directoryServiceId":10009},"tag_ids":[10012],"published":true,"created_by":1,"created_at":"2026-11-24T07:33:54.94051+00:00","product_code":"topic_directory_spectrum","access_policy":"APPROVAL","status":"PUBLISHED","owner_id":1,"sla_desc":"随来源记录更新","view_count":13,"subscribe_count":0,"updated_at":"2026-11-24T07:33:54.94051+00:00"}
]$records$::jsonb);

CREATE VIEW topic_catalog_entries AS
WITH templates AS (
         SELECT m.topic,
            f.id,
            f.name,
            f.updated_at
           FROM form_template f
             JOIN ( VALUES ('测绘地理'::text,'form_geo_control_points'::text), ('测绘地理'::text,'form_geo_terrain_survey'::text), ('气象水文'::text,'form_meteo_marine_obs'::text), ('气象水文'::text,'form_hydro_tide_current'::text), ('气象水文'::text,'passage_20250423_environment_supplement'::text), ('导航视频'::text,'form_nav_gnss_inspect'::text), ('导航视频'::text,'form_nav_video_patrol'::text), ('电磁频谱'::text,'form_em_spectrum_monitor'::text), ('电磁频谱'::text,'form_em_emitter_registry'::text)) m(topic, target_table) ON f.target_table::text = m.target_table
        ), pipelines AS (
         SELECT m.topic,
            p.id,
            p.name,
            p.enabled,
            p.updated_at
           FROM etl_pipeline p
             JOIN ( VALUES ('目标轨迹'::text,'目标轨迹清洗与航速特征汇总'::text), ('气象水文'::text,'2025年4月23日过航专题·区域气象水文整编'::text)) m(topic, name) ON p.name::text = m.name
        )
 SELECT templates.topic,
    '模板-'::text || templates.id AS entry_id,
    '填报模板'::text AS entry_type,
    templates.name AS title,
    '已登记'::character varying AS status,
    templates.updated_at AS recorded_at
   FROM templates
UNION ALL
 SELECT t.topic,
    '任务-'::text || k.id AS entry_id,
    '填报任务'::text AS entry_type,
    k.title,
        CASE k.status
            WHEN 'OPEN'::text THEN '进行中'::character varying
            WHEN 'ARCHIVED'::text THEN '已归档'::character varying
            ELSE k.status
        END AS status,
    k.created_at AS recorded_at
   FROM form_task k
     JOIN templates t ON t.id = k.template_id
UNION ALL
 SELECT t.topic,
    '提交-'::text || s.id AS entry_id,
    '填报审核'::text AS entry_type,
    t.name AS title,
        CASE s.audit_status
            WHEN 'PENDING_REVIEW'::text THEN '待审核'::character varying
            WHEN 'APPROVED'::text THEN '已通过'::character varying
            WHEN 'REJECTED'::text THEN '已驳回'::character varying
            ELSE s.audit_status
        END AS status,
    COALESCE(s.audited_at, s.submitted_at) AS recorded_at
   FROM form_submission s
     JOIN templates t ON t.id = s.template_id
UNION ALL
 SELECT pipelines.topic,
    '流程-'::text || pipelines.id AS entry_id,
    '整编流程'::text AS entry_type,
    pipelines.name AS title,
        CASE
            WHEN pipelines.enabled THEN '已启用'::text
            ELSE '已停用'::text
        END AS status,
    pipelines.updated_at AS recorded_at
   FROM pipelines
UNION ALL
 SELECT p.topic,
    '运行-'::text || i.id AS entry_id,
    '整编运行'::text AS entry_type,
    p.name AS title,
        CASE i.status
            WHEN 'SUCCESS'::text THEN '已完成'::character varying
            WHEN 'FAILED'::text THEN '失败'::character varying
            WHEN 'RUNNING'::text THEN '运行中'::character varying
            ELSE i.status
        END AS status,
    COALESCE(i.finished_at, i.started_at, i.created_at) AS recorded_at
   FROM task_instance i
     JOIN pipelines p ON p.id = i.task_id
  WHERE i.task_type::text = 'ETL'::text;
CREATE VIEW topic_directory_survey AS
SELECT entry_id,
    entry_type,
    title,
    status,
    recorded_at
   FROM topic_catalog_entries
  WHERE topic = '测绘地理'::text;
CREATE VIEW topic_directory_weather AS
SELECT entry_id,
    entry_type,
    title,
    status,
    recorded_at
   FROM topic_catalog_entries
  WHERE topic = '气象水文'::text;
CREATE VIEW topic_directory_track AS
SELECT entry_id,
    entry_type,
    title,
    status,
    recorded_at
   FROM topic_catalog_entries
  WHERE topic = '目标轨迹'::text;
CREATE VIEW topic_directory_navigation AS
SELECT entry_id,
    entry_type,
    title,
    status,
    recorded_at
   FROM topic_catalog_entries
  WHERE topic = '导航视频'::text;
CREATE VIEW topic_directory_spectrum AS
SELECT entry_id,
    entry_type,
    title,
    status,
    recorded_at
   FROM topic_catalog_entries
  WHERE topic = '电磁频谱'::text;
SELECT setval(pg_get_serial_sequence('ds_datasource','id'), greatest((SELECT max(id) FROM ds_datasource), (SELECT last_value FROM ds_datasource_id_seq)));
SELECT setval(pg_get_serial_sequence('ds_file_resource','id'), greatest((SELECT max(id) FROM ds_file_resource), (SELECT last_value FROM ds_file_resource_id_seq)));
SELECT setval(pg_get_serial_sequence('etl_pipeline','id'), greatest((SELECT max(id) FROM etl_pipeline), (SELECT last_value FROM etl_pipeline_id_seq)));
SELECT setval(pg_get_serial_sequence('form_template','id'), greatest((SELECT max(id) FROM form_template), (SELECT last_value FROM form_template_id_seq)));
SELECT setval(pg_get_serial_sequence('form_task','id'), greatest((SELECT max(id) FROM form_task), (SELECT last_value FROM form_task_id_seq)));
SELECT setval(pg_get_serial_sequence('form_import_job','id'), greatest((SELECT max(id) FROM form_import_job), (SELECT last_value FROM form_import_job_id_seq)));
SELECT setval(pg_get_serial_sequence('form_submission','id'), greatest((SELECT max(id) FROM form_submission), (SELECT last_value FROM form_submission_id_seq)));
SELECT setval(pg_get_serial_sequence('dq_model','id'), greatest((SELECT max(id) FROM dq_model), (SELECT last_value FROM dq_model_id_seq)));
SELECT setval(pg_get_serial_sequence('dq_rule','id'), greatest((SELECT max(id) FROM dq_rule), (SELECT last_value FROM dq_rule_id_seq)));
SELECT setval(pg_get_serial_sequence('dq_plan','id'), greatest((SELECT max(id) FROM dq_plan), (SELECT last_value FROM dq_plan_id_seq)));
SELECT setval(pg_get_serial_sequence('task_instance','id'), greatest((SELECT max(id) FROM task_instance), (SELECT last_value FROM task_instance_id_seq)));
SELECT setval(pg_get_serial_sequence('dq_report','id'), greatest((SELECT max(id) FROM dq_report), (SELECT last_value FROM dq_report_id_seq)));
SELECT setval(pg_get_serial_sequence('dq_metric_history','id'), greatest((SELECT max(id) FROM dq_metric_history), (SELECT last_value FROM dq_metric_history_id_seq)));
SELECT setval(pg_get_serial_sequence('data_tag','id'), greatest((SELECT max(id) FROM data_tag), (SELECT last_value FROM data_tag_id_seq)));
SELECT setval(pg_get_serial_sequence('data_resource','id'), greatest((SELECT max(id) FROM data_resource), (SELECT last_value FROM data_resource_id_seq)));
SELECT setval(pg_get_serial_sequence('data_resource_column','id'), greatest((SELECT max(id) FROM data_resource_column), (SELECT last_value FROM data_resource_column_id_seq)));
SELECT setval(pg_get_serial_sequence('data_service_api','id'), greatest((SELECT max(id) FROM data_service_api), (SELECT last_value FROM data_service_api_id_seq)));
SELECT setval(pg_get_serial_sequence('data_service_api_version','id'), greatest((SELECT max(id) FROM data_service_api_version), (SELECT last_value FROM data_service_api_version_id_seq)));
SELECT setval(pg_get_serial_sequence('data_product','id'), greatest((SELECT max(id) FROM data_product), (SELECT last_value FROM data_product_id_seq)));

SELECT setval(pg_get_serial_sequence('task_node_log','id'), greatest((SELECT max(id) FROM task_node_log),(SELECT last_value FROM task_node_log_id_seq)));
