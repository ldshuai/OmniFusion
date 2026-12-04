package com.datacollect.place;

import com.datacollect.common.BusinessException;
import com.datacollect.etl.DagModels;
import com.datacollect.etl.flink.FlinkRestClient;
import com.datacollect.service.gateway.InMemoryGatewayResultCache;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * 跨源地名治理编排与蓝绿发布协调服务 (S3)：
 * 1. 预置 1.4 填报模板《标准地名补录与异常纠偏单》、1.3 爬虫流程《GeoNames 每日增量变更采集》与 2 条 Flink ETL 流水线；
 * 2. 触发 Pipeline 1 (ODS -> DWD) Flink 标准化入仓与旁路质检；
 * 3. 编排 Pipeline 2 (DWD -> DWS 蓝绿双槽 + ES 物理索引 -> 强守恒核验 -> PG 单事务原子切流 + ES 别名切换)。
 */
@Service
@Order(80)
public class PlaceGovernanceService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PlaceGovernanceService.class);
    private static final String ES_ALIAS = "place-fused-search";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final FlinkRestClient flinkRestClient;
    private final TransactionTemplate txTemplate;
    private final InMemoryGatewayResultCache gatewayResultCache;
    private final String pgJdbcUrl;
    private final String pgUser;
    private final String pgPass;
    private final String esBaseUrl;
    private final String esUser;
    private final String esPass;
    private final String esAuthHeader;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public PlaceGovernanceService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            FlinkRestClient flinkRestClient,
            PlatformTransactionManager txManager,
            InMemoryGatewayResultCache gatewayResultCache,
            @Value("${spring.datasource.url}") String pgJdbcUrl,
            @Value("${spring.datasource.username}") String pgUser,
            @Value("${spring.datasource.password}") String pgPass,
            @Value("${dc.es.base-url:http://elasticsearch:9200}") String esBaseUrl,
            @Value("${dc.es.username:elastic}") String esUser,
            @Value("${dc.es.password:DcElastic@2026}") String esPass) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.flinkRestClient = flinkRestClient;
        this.txTemplate = new TransactionTemplate(txManager);
        this.gatewayResultCache = gatewayResultCache;
        this.pgJdbcUrl = pgJdbcUrl;
        this.pgUser = pgUser;
        this.pgPass = pgPass;
        this.esBaseUrl = esBaseUrl.replaceAll("/+$", "");
        this.esUser = esUser;
        this.esPass = esPass;
        this.esAuthHeader = (esUser != null && !esUser.isBlank())
                ? "Basic " + Base64.getEncoder().encodeToString((esUser + ":" + (esPass == null ? "" : esPass)).getBytes(StandardCharsets.UTF_8))
                : null;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            seedPlaceFormTemplate();
            seedPlaceSpiderFlow();
            seedPlaceEtlPipelines();
        } catch (Exception e) {
            log.warn("Pre-seeding place governance templates/pipelines encountered warning: {}", e.getMessage());
        }
    }

    private void seedPlaceFormTemplate() {
        String tplName = "标准地名补录与异常纠偏单";
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM form_template WHERE name = ?", Integer.class, tplName);
        if (cnt != null && cnt > 0) return;

        long dsId = queryDefaultPgDatasourceId();
        String schemaJson = """
                {
                  "version": "1.0",
                  "layout": {"columns": 2},
                  "fields": [
                    {"key": "source_id", "label": "人工地名编码", "widget": "INPUT", "required": true},
                    {"key": "origin_quarantine_id", "label": "原质检隔离记录ID", "widget": "NUMBER", "required": false},
                    {"key": "name_zh", "label": "中文标准名称", "widget": "INPUT", "required": true},
                    {"key": "primary_name", "label": "外文/主名称", "widget": "INPUT", "required": true},
                    {"key": "aliases", "label": "多语别名(逗号分隔)", "widget": "INPUT", "required": false},
                    {"key": "category_group", "label": "13大类编码", "widget": "SELECT", "required": true,
                     "options": ["administrative","settlement","water","terrain","island_coast","transport","facility","landmark_heritage","military_defense","nature_protected","economy_industry","agriculture_landuse","region_misc"]},
                    {"key": "category_code", "label": "标准细类编码", "widget": "INPUT", "required": true},
                    {"key": "category_name", "label": "标准细类名称", "widget": "INPUT", "required": true},
                    {"key": "object_status", "label": "对象状态", "widget": "SELECT", "required": true, "options": ["active","historical","abandoned","destroyed"]},
                    {"key": "display_tier", "label": "展示档位(1-6)", "widget": "NUMBER", "required": true, "min": 1, "max": 6},
                    {"key": "lon", "label": "经度(WGS84)", "widget": "NUMBER", "required": true, "min": -180, "max": 180},
                    {"key": "lat", "label": "纬度(WGS84)", "widget": "NUMBER", "required": true, "min": -90, "max": 90}
                  ],
                  "logicRules": []
                }
                """;
        Long tplId = jdbc.queryForObject(
                "INSERT INTO form_template (name, mode, datasource_id, target_table, schema_json, created_by) VALUES (?, 'MANUAL', ?, 'ods_place_manual', CAST(? AS JSONB), 1) RETURNING id",
                Long.class, tplName, dsId, schemaJson);
        if (tplId != null) {
            jdbc.update(
                    "INSERT INTO form_task (template_id, title, assignee_ids, reviewer_id, deadline, status, created_by) VALUES (?, ?, CAST('[1]' AS JSONB), 1, NOW() + INTERVAL '365 day', 'OPEN', 1)",
                    tplId, "地名质检异常认领与标准地名补录任务");
        }
        log.info("Pre-seeded form template '{}' (id={})", tplName, tplId);
    }

    private void seedPlaceSpiderFlow() {
        String flowName = "GeoNames 每日增量变更采集";
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM spider_flow WHERE name = ?", Integer.class, flowName);
        if (cnt != null && cnt > 0) return;

        long dsId = queryDefaultPgDatasourceId();
        String flowJson = """
                {
                  "version": "1.0",
                  "nodes": [
                    {"id": "gn_start", "type": "START", "label": "开始", "position": {"x": 80, "y": 140}, "params": {}},
                    {"id": "gn_crawl", "type": "CRAWL", "label": "拉取GeoNames增量TSV", "position": {"x": 360, "y": 140},
                     "params": {"method": "GET", "url": "http://localhost:8000/demo-site/geonames-modifications.txt",
                                "headers": {"User-Agent": "DataCollectPlaceSpider/2.0"}, "bodyType": "NONE",
                                "delayMs": 50, "timeoutSec": 15, "retries": 2, "dedupUrl": false, "verifyTls": false,
                                "extractors": [{"name": "lines", "mode": "REGEX", "expr": "(?m)^\\\\d+\\\\t[^\\\\r\\\\n]+$", "multiple": true}]}},
                    {"id": "gn_sql", "type": "SQL", "label": "写入增量变更表", "position": {"x": 680, "y": 140},
                     "params": {"datasourceId": %d, "iterateVar": "lines",
                                "sql": "INSERT INTO ods_place_spider_delta (source_type, source_id, action_type, raw_payload) VALUES ('geonames', split_part('{{item}}', E'\\\\t', 1), 'UPSERT', jsonb_build_object('rawLine', '{{item}}'))"}},
                    {"id": "gn_end", "type": "END", "label": "结束", "position": {"x": 960, "y": 140}, "params": {}}
                  ],
                  "edges": [
                    {"id": "e1", "source": "gn_start", "target": "gn_crawl"},
                    {"id": "e2", "source": "gn_crawl", "target": "gn_sql", "condition": "{{len(lines) > 0}}"},
                    {"id": "e3", "source": "gn_sql", "target": "gn_end"}
                  ]
                }
                """.formatted(dsId);
        jdbc.update(
                "INSERT INTO spider_flow (name, description, flow_json, schedule_type, schedule_expr, enabled) VALUES (?, ?, CAST(? AS JSONB), 'MANUAL', '0 0 2 * * ?', FALSE)",
                flowName, "采集 GeoNames 每日增量变更（离线内置 /demo-site/geonames-modifications.txt 模拟源）并写入 ods_place_spider_delta", flowJson);
        log.info("Pre-seeded spider flow '{}'", flowName);
    }

    private void seedPlaceEtlPipelines() {
        String p1Name = "全球 GeoNames 与中国 OSM 多源流式标准化入仓（ODS → DWD）";
        Integer c1 = jdbc.queryForObject("SELECT COUNT(*) FROM etl_pipeline WHERE name = ?", Integer.class, p1Name);
        if (c1 == null || c1 == 0) {
            long dsId = queryDefaultPgDatasourceId();
            String dag1 = """
                    {
                      "version": "2.0",
                      "jobMode": "PLACE_DWD_STANDARDIZE",
                      "nodes": [
                        {"id": "geo_src", "operatorKey": "csv_input", "label": "GeoNames allCountries.zip", "position": {"x": 80, "y": 60}, "params": {"fileId": 70, "delimiter": "\\\\t", "hasHeader": false, "zipEntry": "allCountries.txt", "quoteChar": "NONE"}},
                        {"id": "osm_src", "operatorKey": "spatial_file_input", "label": "OSM china.osm.pbf", "position": {"x": 80, "y": 220}, "params": {"fileId": 73, "format": "OSM_PBF", "layer": "ALL", "requiredTagKeys": "name,name:zh"}},
                        {"id": "geo_pt", "operatorKey": "spatial_make_point", "label": "构建点几何", "position": {"x": 360, "y": 60}, "params": {"lonField": "longitude", "latField": "latitude", "targetGeomField": "geom"}},
                        {"id": "osm_fix", "operatorKey": "spatial_validate_fix", "label": "几何拓扑修复", "position": {"x": 360, "y": 220}, "params": {"geomField": "geom_wkb", "autoFix": true}},
                        {"id": "osm_simp", "operatorKey": "spatial_simplify", "label": "保拓扑抽稀(0.0008)", "position": {"x": 620, "y": 220}, "params": {"geomField": "geom_wkb", "targetGeomField": "geom_simplified", "tolerance": 0.0008}},
                        {"id": "dwd_gate", "operatorKey": "quality_gate", "label": "质量门禁(旁路隔离)", "position": {"x": 880, "y": 140}, "params": {"scoreThreshold": 60, "failAction": "QUARANTINE", "quarantineTable": "dq_place_quarantine"}},
                        {"id": "dwd_sink", "operatorKey": "table_output", "label": "写入 dwd_place_standard", "position": {"x": 1140, "y": 140}, "params": {"datasourceId": %d, "tableName": "dwd_place_standard", "writeMode": "UPSERT", "upsertKeys": "source_type,source_id", "geomColumns": "geom,geom_simplified"}}
                      ],
                      "edges": [
                        {"id": "e1", "source": "geo_src", "target": "geo_pt"},
                        {"id": "e2", "source": "osm_src", "target": "osm_fix"},
                        {"id": "e3", "source": "osm_fix", "target": "osm_simp"},
                        {"id": "e4", "source": "geo_pt", "target": "dwd_gate"},
                        {"id": "e5", "source": "osm_simp", "target": "dwd_gate"},
                        {"id": "e6", "source": "dwd_gate", "target": "dwd_sink"}
                      ]
                    }
                    """.formatted(dsId);
            jdbc.update(
                    "INSERT INTO etl_pipeline (name, description, dag_json, engine_mode, schedule_type, enabled, created_by) VALUES (?, ?, CAST(? AS JSONB), 'FLINK', 'MANUAL', FALSE, 1)",
                    p1Name, "读取 GeoNames + OSM PBF + 人工填报，经维表分类、保拓扑修复与抽稀、旁路质检后入仓 dwd_place_standard", dag1);
        }

        String p2Name = "跨源空间互补融合与 ES 检索蓝绿发布（DWD → DWS → ES）";
        long dsIdForPlace = queryDefaultPgDatasourceId();
        long esDsIdForPlace = queryDefaultEsDatasourceId();
        String dag2 = """
                {
                  "version": "2.0",
                  "jobMode": "PLACE_DWS_FUSE_AND_PUBLISH",
                  "nodes": [
                    {"id": "dwd_all", "operatorKey": "table_input", "label": "DWD统一标准地名表", "position": {"x": 60, "y": 160}, "params": {"datasourceId": %d, "tableName": "dwd_place_standard"}},
                    {"id": "osm_filter", "operatorKey": "filter", "label": "过滤 OSM 子集 (source_type='osm')", "position": {"x": 320, "y": 70}, "params": {"condition": "source_type = 'osm'"}},
                    {"id": "geo_filter", "operatorKey": "filter", "label": "过滤 GeoNames 子集 (分区包围盒预过滤)", "position": {"x": 320, "y": 250}, "params": {"condition": "source_type = 'geonames'"}},
                    {"id": "sp_join", "operatorKey": "spatial_join", "label": "分布式空间关联(GeoHash-5 + 跨洋拆桶 + 1:1二分图)", "position": {"x": 620, "y": 160}, "params": {"leftIdField": "std_id", "rightIdField": "std_id", "leftGeomField": "geom_simplified", "rightGeomField": "geom_simplified", "gridPrecision": 5, "equalKeys": "category_group=category_group,object_status=object_status", "extraMatchMode": "NORMALIZED_NAME_INTERSECT", "oneToOne": true}},
                    {"id": "pg_slot", "operatorKey": "table_output", "label": "热冷六分区双槽 dws_place_viewport / detail", "position": {"x": 940, "y": 80}, "params": {"datasourceId": %d, "tableName": "v_dws_place_viewport", "writeMode": "OVERWRITE"}},
                    {"id": "es_idx", "operatorKey": "es_output", "label": "ES place-fused-search-vN", "position": {"x": 940, "y": 240}, "params": {"datasourceId": %d, "indexName": "place-fused-search", "docIdField": "id", "batchSize": 5000}}
                  ],
                  "edges": [
                    {"id": "e0a", "source": "dwd_all", "target": "osm_filter"},
                    {"id": "e0b", "source": "dwd_all", "target": "geo_filter"},
                    {"id": "e1", "source": "osm_filter", "target": "sp_join", "targetPort": 0},
                    {"id": "e2", "source": "geo_filter", "target": "sp_join", "targetPort": 1},
                    {"id": "e3", "source": "sp_join", "target": "pg_slot"},
                    {"id": "e4", "source": "sp_join", "target": "es_idx"}
                  ]
                }
                """.formatted(dsIdForPlace, dsIdForPlace, esDsIdForPlace);
        Integer c2 = jdbc.queryForObject("SELECT COUNT(*) FROM etl_pipeline WHERE name = ?", Integer.class, p2Name);
        if (c2 == null || c2 == 0) {
            jdbc.update(
                    "INSERT INTO etl_pipeline (name, description, dag_json, engine_mode, schedule_type, enabled, created_by) VALUES (?, ?, CAST(? AS JSONB), 'FLINK', 'MANUAL', FALSE, 1)",
                    p2Name, "Flink GeoHash-5 空间关联 + 跨洋宏区无损拆桶 + PG 热冷六分区 GeoHash 聚簇双槽 + ES 蓝绿重建 + 强守恒核验 + 单事务原子切流", dag2);
        } else {
            jdbc.update(
                    "UPDATE etl_pipeline SET description = ?, dag_json = CAST(? AS JSONB), updated_at = NOW() WHERE name = ? AND (dag_json::text LIKE '%v_dws_place_fused%' OR dag_json::text NOT LIKE '%leftGeomField%')",
                    "Flink GeoHash-5 空间关联 + 跨洋宏区无损拆桶 + PG 热冷六分区 GeoHash 聚簇双槽 + ES 蓝绿重建 + 强守恒核验 + 单事务原子切流", dag2, p2Name);
        }

        seedRegionalOsmPipeline(
                "台湾 OSM 地名流式标准化入仓（ODS → DWD）",
                "流式解析台湾 OSM PBF（SortedNodeStore + SortedWayStore），执行 58 条标签规则、TW 三级国家码解析、分档保拓扑抽稀与旁路质检，幂等 UPSERT 入仓 dwd_place_standard",
                "taiwan%.pbf", 74L, "OSM taiwan-261201.osm.pbf", "TW", dsIdForPlace);

        seedRegionalOsmPipeline(
                "日本 OSM 地名流式标准化入仓（ODS → DWD）",
                "流式解析日本 OSM PBF（SortedNodeStore + SortedWayStore），执行 58 条标签规则、JP 三级国家码解析、分档保拓扑抽稀与旁路质检，幂等 UPSERT 入仓 dwd_place_standard",
                "japan%.pbf", 75L, "OSM japan-latest.osm.pbf", "JP", dsIdForPlace);

        seedRegionalOsmPipeline(
                "美国 OSM 地名流式标准化入仓（ODS → DWD）",
                "流式解析美国 OSM PBF（SortedNodeStore + SortedWayStore），执行 58 条标签规则、US 三级国家码解析、分档保拓扑抽稀与旁路质检，幂等 UPSERT 入仓 dwd_place_standard",
                "us%.pbf", 76L, "OSM us-latest.osm.pbf", "US", dsIdForPlace);

        seedZeroCodeVerificationPipeline(dsIdForPlace);
        seedZeroCodeBlueGreenPipeline(dsIdForPlace, esDsIdForPlace);
    }

    private void seedRegionalOsmPipeline(String name, String description, String filePattern, long fallbackFileId,
                                         String srcLabel, String defaultCountryCode, long dsId) {
        List<Long> fids = jdbc.queryForList(
                "SELECT id FROM ds_file_resource WHERE LOWER(name) LIKE ? ORDER BY id DESC LIMIT 1",
                Long.class, filePattern);
        long fileId = fids.isEmpty() ? fallbackFileId : fids.get(0);
        String dag = buildRegionalOsmDag(srcLabel, fileId, defaultCountryCode, dsId);

        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM etl_pipeline WHERE name = ?", Integer.class, name);
        if (cnt != null && cnt > 0) {
            jdbc.update(
                    "UPDATE etl_pipeline SET dag_json = CAST(? AS JSONB), updated_at = NOW() WHERE name = ? AND dag_json::text NOT LIKE '%scoreThreshold%'",
                    dag, name);
            return;
        }
        jdbc.update(
                "INSERT INTO etl_pipeline (name, description, dag_json, engine_mode, schedule_type, enabled, created_by) VALUES (?, ?, CAST(? AS JSONB), 'FLINK', 'MANUAL', FALSE, 1)",
                name, description, dag);
        log.info("Pre-seeded regional OSM ETL pipeline '{}' (fileId={}, defaultCountryCode={})", name, fileId, defaultCountryCode);
    }

    private void seedZeroCodeVerificationPipeline(long pgDsId) {
        String name = "FlinkSQL 与 PG 分阶段零代码编排验证（地名抽样）";
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM etl_pipeline WHERE name = ?", Integer.class, name);
        if (cnt != null && cnt > 0) return;

        try {
            Map<String, Object> dag = new LinkedHashMap<>();
            dag.put("version", "2.0");
            dag.put("jobMode", "STAGED_ZERO_CODE");
            dag.put("nodes", List.of(
                    Map.of("id", "prep_tmp", "operatorKey", "pg_sql_script", "label", "Stage1: 准备验证临时表",
                            "position", Map.of("x", 80, "y", 140),
                            "params", Map.of(
                                    "datasourceId", pgDsId,
                                    "transactional", true,
                                    "sql", "CREATE TABLE IF NOT EXISTS tmp_flinksql_place_verify (std_id TEXT, country_code VARCHAR(16), display_name TEXT, category_group VARCHAR(64), display_tier INT); TRUNCATE TABLE tmp_flinksql_place_verify;"
                            )),
                    Map.of("id", "sample_in", "operatorKey", "sql_input", "label", "Stage2: 抽样读取 DWD 地名(200条)",
                            "position", Map.of("x", 340, "y", 140),
                            "params", Map.of(
                                    "datasourceId", pgDsId,
                                    "sql", "SELECT std_id::text AS std_id, COALESCE(country_code, 'UNK') AS country_code, display_name, category_group, display_tier::int AS display_tier FROM dwd_place_standard WHERE display_tier <= 4 LIMIT 200"
                            )),
                    Map.of("id", "sql_tx", "operatorKey", "flink_sql", "label", "Stage2: Flink SQL 流内转换",
                            "position", Map.of("x", 600, "y", 140),
                            "params", Map.of(
                                    "mode", "TRANSFORM",
                                    "inputSchema", "std_id:STRING,country_code:STRING,display_name:STRING,category_group:STRING,display_tier:INT",
                                    "sql", "SELECT std_id, UPPER(country_code) AS country_code, display_name, category_group, display_tier FROM input WHERE display_tier <= 4"
                            )),
                    Map.of("id", "tmp_out", "operatorKey", "table_output", "label", "Stage2: 写入验证表",
                            "position", Map.of("x", 860, "y", 140),
                            "params", Map.of(
                                    "datasourceId", pgDsId,
                                    "tableName", "tmp_flinksql_place_verify",
                                    "writeMode", "APPEND"
                            )),
                    Map.of("id", "assert_gate", "operatorKey", "pg_sql_script", "label", "Stage3: 守恒断言门禁",
                            "position", Map.of("x", 1120, "y", 140),
                            "params", Map.of(
                                    "datasourceId", pgDsId,
                                    "transactional", true,
                                    "sql", "SELECT COUNT(*) FROM tmp_flinksql_place_verify;",
                                    "assertSql", "SELECT COUNT(*) = 200 FROM tmp_flinksql_place_verify"
                            ))
            ));
            dag.put("edges", List.of(
                    Map.of("id", "e1", "source", "prep_tmp", "target", "sample_in"),
                    Map.of("id", "e2", "source", "sample_in", "target", "sql_tx"),
                    Map.of("id", "e3", "source", "sql_tx", "target", "tmp_out"),
                    Map.of("id", "e4", "source", "tmp_out", "target", "assert_gate")
            ));
            jdbc.update(
                    "INSERT INTO etl_pipeline (name, description, dag_json, engine_mode, schedule_type, enabled, created_by) VALUES (?, ?, CAST(? AS JSONB), 'FLINK', 'MANUAL', FALSE, 1)",
                    name, "秒级端到端验证 pg_sql_script -> sql_input -> flink_sql(TRANSFORM) -> table_output -> pg_sql_script(assertSql) 多阶段编排闭环，对线上数据零影响",
                    objectMapper.writeValueAsString(dag));
            log.info("Pre-seeded zero-code verification pipeline '{}'", name);
        } catch (Exception e) {
            log.warn("Failed to seed zero-code verification pipeline: {}", e.getMessage());
        }
    }

    private void seedZeroCodeBlueGreenPipeline(long pgDsId, long esDsId) {
        String name = "跨源地名融合与 ES 蓝绿发布（SQL 零代码编排版）";
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM etl_pipeline WHERE name = ?", Integer.class, name);
        if (cnt != null && cnt > 0) return;

        try {
            Map<String, Object> dag = new LinkedHashMap<>();
            dag.put("version", "2.0");
            dag.put("jobMode", "STAGED_ZERO_CODE");
            dag.put("blueGreenContext", Map.of(
                    "stateDatasourceId", pgDsId,
                    "stateQuerySql", "SELECT publish_version, active_slot, active_es_index FROM dws_place_publication_state WHERE singleton_id = 1",
                    "esAlias", ES_ALIAS
            ));

            String prepSql = """
                    TRUNCATE TABLE dws_place_cross_link_slot_${inactive_slot_lower};
                    TRUNCATE TABLE dws_place_viewport_slot_${inactive_slot_lower};
                    TRUNCATE TABLE dws_place_detail_slot_${inactive_slot_lower};
                    INSERT INTO dim_place_category_dict (category_group, category_name)
                    SELECT DISTINCT category_group, category_name FROM dwd_place_standard
                    WHERE category_group IS NOT NULL AND category_name IS NOT NULL
                    ON CONFLICT (category_group, category_name) DO NOTHING;
                    DROP INDEX IF EXISTS idx_vp_${inactive_slot_lower}_t1_geom;
                    DROP INDEX IF EXISTS idx_vp_${inactive_slot_lower}_t2_geom;
                    DROP INDEX IF EXISTS idx_vp_${inactive_slot_lower}_t3_geom;
                    DROP INDEX IF EXISTS idx_vp_${inactive_slot_lower}_t4_geom;
                    DROP INDEX IF EXISTS idx_vp_${inactive_slot_lower}_t5_geom;
                    DROP INDEX IF EXISTS idx_vp_${inactive_slot_lower}_t6_geom;
                    """;

            String osmInSql = """
                    SELECT std_id::text AS std_id, source_id, name_zh, primary_name, display_name,
                           aliases::text AS aliases, category_group, category_code, object_status,
                           country_code, match_max_dist_m, ST_AsBinary(geom_simplified) AS geom_simplified
                    FROM dwd_place_standard WHERE source_type = 'osm'
                    """;

            String geoInSql = """
                    WITH osm_boxes AS (
                        SELECT ST_SetSRID(ST_Expand(ST_Extent(geom_simplified), 0.1), 4326) AS box
                        FROM dwd_place_standard WHERE source_type = 'osm'
                        GROUP BY COALESCE(country_code, 'UNKNOWN')
                    )
                    SELECT g.std_id::text AS std_id, g.source_id, g.name_zh, g.primary_name, g.display_name,
                           g.aliases::text AS aliases, g.category_group, g.category_code, g.object_status,
                           g.country_code, g.match_max_dist_m, ST_AsBinary(g.geom_simplified) AS geom_simplified
                    FROM dwd_place_standard g
                    WHERE g.source_type = 'geonames'
                      AND EXISTS (SELECT 1 FROM osm_boxes b WHERE g.geom_simplified && b.box AND ST_Intersects(g.geom_simplified, b.box))
                    """;

            String buildHotColdSql = """
                    INSERT INTO dws_place_detail_slot_${inactive_slot_lower} (
                        id, display_tier, object_status, source_mode, is_fused, geom_kind, category_id,
                        population, elevation, bbox_min_lon, bbox_min_lat, bbox_max_lon, bbox_max_lat,
                        display_name, name_zh, primary_name, aliases, category_code, country_code, admin1_code, admin2_code,
                        linked_sources, geom_full, updated_at
                    )
                    SELECT md5('fused:' || o.std_id::text || ':' || g.std_id::text)::uuid,
                           LEAST(o.display_tier, g.display_tier),
                           CASE o.object_status WHEN 'active' THEN 1 WHEN 'historical' THEN 2 WHEN 'abandoned' THEN 3 WHEN 'destroyed' THEN 4 ELSE 1 END,
                           1, TRUE, CASE o.geom_kind WHEN 'point' THEN 1 WHEN 'line' THEN 2 ELSE 3 END, c.category_id,
                           COALESCE(g.population, o.population), COALESCE(g.elevation, o.elevation),
                           ST_XMin(o.geom), ST_YMin(o.geom), ST_XMax(o.geom), ST_YMax(o.geom),
                           COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, ''), o.display_name),
                           COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, '')),
                           COALESCE(NULLIF(g.primary_name, ''), o.primary_name),
                           COALESCE((SELECT jsonb_agg(DISTINCT elem) FROM (
                               SELECT jsonb_array_elements_text(o.aliases) AS elem
                               UNION SELECT jsonb_array_elements_text(g.aliases) AS elem
                               UNION SELECT o.primary_name WHERE o.primary_name IS NOT NULL AND o.primary_name <> ''
                               UNION SELECT g.primary_name WHERE g.primary_name IS NOT NULL AND g.primary_name <> ''
                               UNION SELECT o.name_zh WHERE o.name_zh IS NOT NULL AND o.name_zh <> ''
                               UNION SELECT g.name_zh WHERE g.name_zh IS NOT NULL AND g.name_zh <> ''
                           ) u WHERE elem IS NOT NULL AND elem <> '' AND elem <> COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, ''), o.display_name)), '[]'::jsonb),
                           CASE WHEN o.category_code LIKE 'unspecified_%' AND g.category_code NOT LIKE 'unspecified_%' THEN g.category_code ELSE o.category_code END,
                           COALESCE(g.country_code, o.country_code), COALESCE(g.admin1_code, o.admin1_code), COALESCE(g.admin2_code, o.admin2_code),
                           jsonb_build_object('osm', jsonb_build_object('stdId', o.std_id::text, 'sourceId', o.source_id, 'rawCategory', o.raw_category, 'geomKind', o.geom_kind),
                                              'geonames', jsonb_build_object('stdId', g.std_id::text, 'sourceId', g.source_id, 'rawCategory', g.raw_category, 'countryCode', g.country_code),
                                              'matchScore', l.match_score, 'distanceMeters', l.distance_meters, 'matchedName', l.matched_name),
                           o.geom, NOW()
                    FROM dws_place_cross_link_slot_${inactive_slot_lower} l
                    JOIN dwd_place_standard o ON o.std_id = l.osm_std_id
                    JOIN dwd_place_standard g ON g.std_id = l.geonames_std_id
                    JOIN dim_place_category_dict c ON c.category_group = o.category_group
                     AND c.category_name = CASE WHEN o.category_code LIKE 'unspecified_%' AND g.category_code NOT LIKE 'unspecified_%' THEN g.category_name ELSE o.category_name END;

                    INSERT INTO dws_place_detail_slot_${inactive_slot_lower} (
                        id, display_tier, object_status, source_mode, is_fused, geom_kind, category_id,
                        population, elevation, bbox_min_lon, bbox_min_lat, bbox_max_lon, bbox_max_lat,
                        display_name, name_zh, primary_name, aliases, category_code, country_code, admin1_code, admin2_code,
                        linked_sources, geom_full, updated_at
                    )
                    SELECT d.std_id, d.display_tier,
                           CASE d.object_status WHEN 'active' THEN 1 WHEN 'historical' THEN 2 WHEN 'abandoned' THEN 3 WHEN 'destroyed' THEN 4 ELSE 1 END,
                           CASE d.source_type WHEN 'geonames' THEN 2 WHEN 'osm' THEN 3 ELSE 4 END, FALSE,
                           CASE d.geom_kind WHEN 'point' THEN 1 WHEN 'line' THEN 2 ELSE 3 END, c.category_id,
                           d.population, d.elevation, ST_XMin(d.geom), ST_YMin(d.geom), ST_XMax(d.geom), ST_YMax(d.geom),
                           d.display_name, d.name_zh, d.primary_name, d.aliases, d.category_code, d.country_code, d.admin1_code, d.admin2_code,
                           jsonb_build_object(d.source_type, jsonb_build_object('stdId', d.std_id::text, 'sourceId', d.source_id, 'rawCategory', d.raw_category, 'geomKind', d.geom_kind)),
                           d.geom, NOW()
                    FROM dwd_place_standard d
                    JOIN dim_place_category_dict c ON c.category_group = d.category_group AND c.category_name = d.category_name
                    LEFT JOIN dws_place_cross_link_slot_${inactive_slot_lower} lo ON lo.osm_std_id = d.std_id
                    LEFT JOIN dws_place_cross_link_slot_${inactive_slot_lower} lg ON lg.geonames_std_id = d.std_id
                    WHERE lo.osm_std_id IS NULL AND lg.geonames_std_id IS NULL;

                    DO $$
                    DECLARE t INT;
                    BEGIN
                        FOR t IN 1..6 LOOP
                            EXECUTE format(
                                'INSERT INTO dws_place_viewport_slot_${inactive_slot_lower}_t%s (id, display_tier, object_status, source_mode, is_fused, geom_kind, category_id, population, display_name, geom_simplified) ' ||
                                'SELECT d.id, d.display_tier, d.object_status, d.source_mode, d.is_fused, d.geom_kind, d.category_id, d.population, d.display_name, o.geom_simplified ' ||
                                'FROM dws_place_detail_slot_${inactive_slot_lower} d ' ||
                                'JOIN dwd_place_standard o ON o.std_id = COALESCE(NULLIF(d.linked_sources->''osm''->>''stdId'', '''')::uuid, d.id) ' ||
                                'WHERE d.display_tier = %s ' ||
                                'ORDER BY ST_GeoHash(ST_PointOnSurface(o.geom_simplified), 6), d.population DESC NULLS LAST',
                                t, t);
                            EXECUTE format(
                                'CREATE INDEX idx_vp_${inactive_slot_lower}_t%s_geom ON dws_place_viewport_slot_${inactive_slot_lower}_t%s USING gist (geom_simplified) WITH (fillfactor = 100) WHERE object_status = 1',
                                t, t);
                        END LOOP;
                    END $$;
                    """;

            String vacuumSql = """
                    VACUUM (FREEZE, ANALYZE) dws_place_cross_link_slot_${inactive_slot_lower};
                    VACUUM (FREEZE, ANALYZE) dws_place_detail_slot_${inactive_slot_lower};
                    VACUUM (FREEZE, ANALYZE) dws_place_viewport_slot_${inactive_slot_lower}_t1;
                    VACUUM (FREEZE, ANALYZE) dws_place_viewport_slot_${inactive_slot_lower}_t2;
                    VACUUM (FREEZE, ANALYZE) dws_place_viewport_slot_${inactive_slot_lower}_t3;
                    VACUUM (FREEZE, ANALYZE) dws_place_viewport_slot_${inactive_slot_lower}_t4;
                    VACUUM (FREEZE, ANALYZE) dws_place_viewport_slot_${inactive_slot_lower}_t5;
                    VACUUM (FREEZE, ANALYZE) dws_place_viewport_slot_${inactive_slot_lower}_t6;
                    ANALYZE dws_place_viewport_slot_${inactive_slot_lower};
                    """;

            String esSrcSql = """
                    SELECT d.id::text AS id, d.display_name AS "displayName", d.primary_name AS "primaryName",
                           d.aliases::text AS aliases, c.category_group AS "categoryGroup",
                           d.category_code AS "categoryCode", c.category_name AS "categoryName",
                           CASE d.object_status WHEN 1 THEN 'active' WHEN 2 THEN 'historical' WHEN 3 THEN 'abandoned' WHEN 4 THEN 'destroyed' ELSE 'active' END AS "objectStatus",
                           CASE d.source_mode WHEN 1 THEN 'fused' WHEN 2 THEN 'geonames' WHEN 3 THEN 'osm' ELSE 'manual' END AS "sourceMode",
                           d.is_fused AS "isFused",
                           CASE d.geom_kind WHEN 1 THEN 'point' WHEN 2 THEN 'line' ELSE 'area' END AS "geomKind",
                           d.display_tier::int AS "displayTier", d.country_code AS "countryCode",
                           d.bbox_min_lon AS "bboxMinLon", d.bbox_min_lat AS "bboxMinLat",
                           d.bbox_max_lon AS "bboxMaxLon", d.bbox_max_lat AS "bboxMaxLat"
                    FROM dws_place_detail_slot_${inactive_slot_lower} d
                    JOIN dim_place_category_dict c ON c.category_id = d.category_id
                    """;

            String conservationAssertSql = """
                    SELECT
                      ((SELECT COUNT(*) FROM dwd_place_standard) - (SELECT COUNT(*) FROM dws_place_cross_link_slot_${inactive_slot_lower}))
                        = (SELECT COUNT(*) FROM dws_place_detail_slot_${inactive_slot_lower})
                      AND (SELECT COUNT(*) FROM dws_place_detail_slot_${inactive_slot_lower})
                        = (SELECT COUNT(*) FROM dws_place_viewport_slot_${inactive_slot_lower})
                      AND (SELECT COUNT(*) FROM dws_place_detail_slot_${inactive_slot_lower}) = ${es_new_count}
                    """;

            String atomicSwitchSql = """
                    CREATE OR REPLACE VIEW v_dws_place_cross_link AS SELECT * FROM dws_place_cross_link_slot_${inactive_slot_lower};
                    CREATE OR REPLACE VIEW v_dws_place_viewport AS SELECT * FROM dws_place_viewport_slot_${inactive_slot_lower};
                    CREATE OR REPLACE VIEW v_dws_place_detail AS SELECT * FROM dws_place_detail_slot_${inactive_slot_lower};
                    UPDATE dws_place_publication_state
                       SET publish_version   = ${next_version},
                           active_slot       = '${inactive_slot}',
                           active_es_index   = '${new_es_index}',
                           dwd_source_count  = (SELECT COUNT(*) FROM dwd_place_standard),
                           cross_link_count  = (SELECT COUNT(*) FROM dws_place_cross_link_slot_${inactive_slot_lower}),
                           fused_total_count = (SELECT COUNT(*) FROM dws_place_detail_slot_${inactive_slot_lower}),
                           published_at      = NOW()
                     WHERE singleton_id = 1;
                    """;

            String cleanupOldSql = """
                    TRUNCATE TABLE dws_place_cross_link_slot_${active_slot_lower};
                    TRUNCATE TABLE dws_place_viewport_slot_${active_slot_lower};
                    TRUNCATE TABLE dws_place_detail_slot_${active_slot_lower};
                    """;

            Map<String, Object> esSinkParams = new LinkedHashMap<>();
            esSinkParams.put("datasourceId", esDsId);
            esSinkParams.put("indexName", "${new_es_index}");
            esSinkParams.put("docIdField", "id");
            esSinkParams.put("batchSize", 5000);
            esSinkParams.put("recreateIndex", true);
            esSinkParams.put("refreshIntervalAfter", "30s");
            esSinkParams.put("indexSettingsJson", ES_INDEX_TEMPLATE);

            Map<String, Object> cleanupParams = new LinkedHashMap<>();
            cleanupParams.put("datasourceId", pgDsId);
            cleanupParams.put("transactional", false);
            cleanupParams.put("sql", cleanupOldSql);
            cleanupParams.put("switchEsAlias", ES_ALIAS);
            cleanupParams.put("esDatasourceId", esDsId);
            cleanupParams.put("deletePrevEsIndex", true);

            dag.put("nodes", List.of(
                    Map.of("id", "prep_slot", "operatorKey", "pg_sql_script", "label", "Stage1: 清空空闲槽与同步字典",
                            "position", Map.of("x", 60, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "transactional", true, "sql", prepSql)),
                    Map.of("id", "osm_in", "operatorKey", "sql_input", "label", "Stage2: 读取 OSM 子集",
                            "position", Map.of("x", 260, "y", 70),
                            "params", Map.of("datasourceId", pgDsId, "sql", osmInSql)),
                    Map.of("id", "geo_in", "operatorKey", "sql_input", "label", "Stage2: 分区包围盒预过滤 GeoNames",
                            "position", Map.of("x", 260, "y", 250),
                            "params", Map.of("datasourceId", pgDsId, "sql", geoInSql)),
                    Map.of("id", "sp_join", "operatorKey", "spatial_join", "label", "Stage2: 空间关联(GeoHash-5 + 1:1二分图)",
                            "position", Map.of("x", 480, "y", 160),
                            "params", Map.of("leftIdField", "std_id", "rightIdField", "std_id",
                                    "leftGeomField", "geom_simplified", "rightGeomField", "geom_simplified",
                                    "distanceExpr", "match_max_dist_m", "gridPrecision", 5,
                                    "equalKeys", "category_group=category_group,object_status=object_status",
                                    "extraMatchMode", "NORMALIZED_NAME_INTERSECT", "oneToOne", true)),
                    Map.of("id", "fmt_link", "operatorKey", "flink_sql", "label", "Stage2: Flink SQL 组装关联表字段",
                            "position", Map.of("x", 700, "y", 160),
                            "params", Map.of(
                                    "mode", "TRANSFORM",
                                    "inputSchema", "left_std_id:STRING,right_std_id:STRING,left_source_id:STRING,right_source_id:STRING,left_category_group:STRING,matched_name:STRING,distance_meters:DOUBLE,match_score:DOUBLE",
                                    "sql", "SELECT MD5(CONCAT('link:', left_std_id, ':', right_std_id)) AS link_id, left_std_id AS osm_std_id, right_std_id AS geonames_std_id, left_source_id AS osm_source_id, right_source_id AS geonames_source_id, left_category_group AS category_group, matched_name, distance_meters, match_score FROM input"
                            )),
                    Map.of("id", "link_out", "operatorKey", "table_output", "label", "Stage2: 写入空闲关联槽",
                            "position", Map.of("x", 920, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "tableName", "dws_place_cross_link_slot_${inactive_slot_lower}", "writeMode", "APPEND")),
                    Map.of("id", "build_hot_cold", "operatorKey", "pg_sql_script", "label", "Stage3: 互补合并 + 六分区GeoHash聚簇 + Partial GiST",
                            "position", Map.of("x", 1140, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "transactional", true, "sql", buildHotColdSql)),
                    Map.of("id", "vacuum_slot", "operatorKey", "pg_sql_script", "label", "Stage4: VACUUM FREEZE ANALYZE",
                            "position", Map.of("x", 1360, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "transactional", false, "sql", vacuumSql)),
                    Map.of("id", "es_src", "operatorKey", "sql_input", "label", "Stage5: 读取冷表轻量文档",
                            "position", Map.of("x", 1580, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "sql", esSrcSql)),
                    Map.of("id", "es_sink", "operatorKey", "es_output", "label", "Stage5: 重建并灌入 ES ${new_es_index}",
                            "position", Map.of("x", 1800, "y", 160),
                            "params", esSinkParams),
                    Map.of("id", "conservation_gate", "operatorKey", "pg_sql_script", "label", "Stage6: 跨库四方守恒断言(失败熔断)",
                            "position", Map.of("x", 2020, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "transactional", true, "sql", "SELECT 1;", "assertSql", conservationAssertSql)),
                    Map.of("id", "atomic_switch", "operatorKey", "pg_sql_script", "label", "Stage7: 单事务切流三视图 + 清网关缓存",
                            "position", Map.of("x", 2240, "y", 160),
                            "params", Map.of("datasourceId", pgDsId, "transactional", true, "sql", atomicSwitchSql, "clearGatewayCache", true)),
                    Map.of("id", "cleanup_old", "operatorKey", "pg_sql_script", "label", "Stage8: 切ES别名 + 清理旧槽与旧索引",
                            "position", Map.of("x", 2460, "y", 160),
                            "params", cleanupParams)
            ));
            dag.put("edges", List.of(
                    Map.of("id", "e1", "source", "prep_slot", "target", "osm_in"),
                    Map.of("id", "e2", "source", "prep_slot", "target", "geo_in"),
                    Map.of("id", "e3", "source", "osm_in", "target", "sp_join", "targetPort", 0),
                    Map.of("id", "e4", "source", "geo_in", "target", "sp_join", "targetPort", 1),
                    Map.of("id", "e5", "source", "sp_join", "target", "fmt_link"),
                    Map.of("id", "e6", "source", "fmt_link", "target", "link_out"),
                    Map.of("id", "e7", "source", "link_out", "target", "build_hot_cold"),
                    Map.of("id", "e8", "source", "build_hot_cold", "target", "vacuum_slot"),
                    Map.of("id", "e9", "source", "vacuum_slot", "target", "es_src"),
                    Map.of("id", "e10", "source", "es_src", "target", "es_sink"),
                    Map.of("id", "e11", "source", "es_sink", "target", "conservation_gate"),
                    Map.of("id", "e12", "source", "conservation_gate", "target", "atomic_switch"),
                    Map.of("id", "e13", "source", "atomic_switch", "target", "cleanup_old")
            ));

            jdbc.update(
                    "INSERT INTO etl_pipeline (name, description, dag_json, engine_mode, schedule_type, enabled, created_by) VALUES (?, ?, CAST(? AS JSONB), 'FLINK', 'MANUAL', FALSE, 1)",
                    name, "零代码侵入版蓝绿发布画布：由 pg_sql_script + sql_input + spatial_join + flink_sql + es_output 串联全部 8 个阶段，无任何 Java 硬编码 SQL",
                    objectMapper.writeValueAsString(dag));
            log.info("Pre-seeded zero-code blue-green pipeline '{}'", name);
        } catch (Exception e) {
            log.warn("Failed to seed zero-code blue-green pipeline: {}", e.getMessage());
        }
    }

    private static String buildRegionalOsmDag(String srcLabel, long fileId, String defaultCountryCode, long dsId) {
        return """
                {
                  "version": "2.0",
                  "jobMode": "PLACE_DWD_STANDARDIZE",
                  "nodes": [
                    {"id": "osm_src", "operatorKey": "spatial_file_input", "label": "%s", "position": {"x": 80, "y": 140}, "params": {"fileId": %d, "format": "OSM_PBF", "layer": "ALL", "requiredTagKeys": "name,name:zh", "defaultCountryCode": "%s"}},
                    {"id": "osm_fix", "operatorKey": "spatial_validate_fix", "label": "几何拓扑修复与58条规则标准化", "position": {"x": 340, "y": 140}, "params": {"geomField": "geom_wkb", "autoFix": true, "validFlagField": "is_geom_valid"}},
                    {"id": "osm_simp", "operatorKey": "spatial_simplify", "label": "分档保拓扑抽稀(T1-2:0.005/T3-4:0.001/T5-6:0.0003)", "position": {"x": 600, "y": 140}, "params": {"geomField": "geom_wkb", "targetGeomField": "geom_simplified", "tolerance": 0.0008}},
                    {"id": "dwd_gate", "operatorKey": "quality_gate", "label": "质量门禁(旁路隔离)", "position": {"x": 860, "y": 140}, "params": {"scoreThreshold": 60, "failAction": "QUARANTINE", "quarantineTable": "dq_place_quarantine"}},
                    {"id": "dwd_sink", "operatorKey": "table_output", "label": "幂等入仓 dwd_place_standard", "position": {"x": 1120, "y": 140}, "params": {"datasourceId": %d, "tableName": "dwd_place_standard", "writeMode": "UPSERT", "upsertKeys": "source_type,source_id", "geomColumns": "geom,geom_simplified"}}
                  ],
                  "edges": [
                    {"id": "e1", "source": "osm_src", "target": "osm_fix"},
                    {"id": "e2", "source": "osm_fix", "target": "osm_simp"},
                    {"id": "e3", "source": "osm_simp", "target": "dwd_gate"},
                    {"id": "e4", "source": "dwd_gate", "target": "dwd_sink"}
                  ]
                }
                """.formatted(srcLabel, fileId, defaultCountryCode, dsId);
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> state = jdbc.queryForMap("SELECT * FROM dws_place_publication_state WHERE singleton_id = 1");
        List<Map<String, Object>> dwdBySource = jdbc.queryForList(
                "SELECT source_type, COUNT(*) AS cnt FROM dwd_place_standard GROUP BY source_type ORDER BY source_type");
        List<Map<String, Object>> quarantineByStatus = jdbc.queryForList(
                "SELECT remediation_status, COUNT(*) AS cnt FROM dq_place_quarantine GROUP BY remediation_status");
        Long geoRules = jdbc.queryForObject("SELECT COUNT(*) FROM dim_place_category_v2", Long.class);
        Long osmRules = jdbc.queryForObject("SELECT COUNT(*) FROM dim_osm_tag_rule_v2", Long.class);
        Long manualCount = jdbc.queryForObject("SELECT COUNT(*) FROM ods_place_manual", Long.class);
        Long spiderDeltaCount = jdbc.queryForObject("SELECT COUNT(*) FROM ods_place_spider_delta", Long.class);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("publicationState", state);
        res.put("dwdBySource", dwdBySource);
        res.put("quarantineByStatus", quarantineByStatus);
        res.put("dimGeoCategoryRules", geoRules);
        res.put("dimOsmTagRules", osmRules);
        res.put("odsManualCount", manualCount);
        res.put("odsSpiderDeltaCount", spiderDeltaCount);
        return res;
    }

    /**
     * 提交 Pipeline 1 (ODS -> DWD) Flink 异步作业。
     */
    public Map<String, Object> submitDwdPipeline(Map<String, Object> req) {
        Long geoFileId = toLong(req.get("geoFileId"));
        Long osmFileId = toLong(req.get("osmFileId"));
        long geoMaxRows = toLong(req.get("geoMaxRows")) != null ? toLong(req.get("geoMaxRows")) : 0L;
        long osmMaxRows = toLong(req.get("osmMaxRows")) != null ? toLong(req.get("osmMaxRows")) : 0L;
        boolean includeManual = !Boolean.FALSE.equals(req.get("includeManual"));
        int parallelism = req.get("parallelism") != null ? Integer.parseInt(req.get("parallelism").toString()) : 4;

        Long pipelineId = findPipelineIdByPrefix("全球 GeoNames");
        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, status, engine_used, started_at) VALUES ('ETL', ?, 'MANUAL', 'RUNNING', 'FLINK', NOW()) RETURNING id",
                Long.class, pipelineId != null ? pipelineId : 0L);

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("jobMode", "PLACE_DWD_STANDARDIZE");
        spec.put("jobName", "place-dwd-standardize-inst-" + instId);
        spec.put("instanceId", instId);
        spec.put("parallelism", parallelism);
        spec.put("jdbcUrl", pgJdbcUrl);
        spec.put("dbUser", pgUser);
        spec.put("dbPass", pgPass);
        spec.put("includeManual", includeManual);
        spec.put("geoMaxRows", geoMaxRows);
        spec.put("osmMaxRows", osmMaxRows);

        if (geoFileId != null) {
            Map<String, Object> f = jdbc.queryForMap("SELECT bucket, object_key, name FROM ds_file_resource WHERE id = ?", geoFileId);
            spec.put("geoUri", "s3a://" + f.get("bucket") + "/" + f.get("object_key"));
            spec.put("geoFileName", f.get("name"));
            spec.put("geoZipEntry", req.getOrDefault("geoZipEntry", "allCountries.txt"));
        }
        if (osmFileId != null) {
            Map<String, Object> f = jdbc.queryForMap("SELECT bucket, object_key, name FROM ds_file_resource WHERE id = ?", osmFileId);
            spec.put("osmUri", "s3a://" + f.get("bucket") + "/" + f.get("object_key"));
            spec.put("osmFileName", f.get("name"));
        }
        if (req.get("defaultCountryCode") != null && !req.get("defaultCountryCode").toString().isBlank()) {
            spec.put("defaultCountryCode", req.get("defaultCountryCode").toString().trim().toUpperCase(Locale.ROOT));
        }

        try {
            String specJson = objectMapper.writeValueAsString(spec);
            String flinkJobId = flinkRestClient.submitJobAsync(specJson, parallelism);
            jdbc.update("UPDATE task_instance SET flink_job_id = ? WHERE id = ?", flinkJobId, instId);
            return Map.of("instanceId", instId, "flinkJobId", flinkJobId, "status", "RUNNING");
        } catch (Exception e) {
            jdbc.update("UPDATE task_instance SET status = 'FAILED', error_message = ?, finished_at = NOW() WHERE id = ?", e.getMessage(), instId);
            throw new BusinessException("提交 DWD 流水线失败: " + e.getMessage());
        }
    }

    /**
     * 编排 Pipeline 2 (DWD -> DWS 蓝绿双槽 + ES 物理索引 -> 强守恒校验 -> PG 单事务原子切流 + ES 别名切换)。
     */
    public Map<String, Object> publishBlueGreen(int parallelism, int esBatchSize) {
        Long pipelineId = findPipelineIdByPrefix("跨源空间互补融合");
        Long instId = jdbc.queryForObject(
                "INSERT INTO task_instance (task_type, task_id, trigger_type, status, engine_used, reconcile_json, started_at) VALUES ('ETL', ?, 'MANUAL', 'RUNNING', 'FLINK', CAST('{\"managedBy\":\"COORDINATOR\"}' AS JSONB), NOW()) RETURNING id",
                Long.class, pipelineId != null ? pipelineId : 0L);
        return publishBlueGreenForInstance(instId, null, parallelism, esBatchSize);
    }

    public Map<String, Object> publishBlueGreenForInstance(Long instId, List<DagModels.DagNode> canvasNodes,
                                                           int parallelism, int esBatchSize) {
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> state = jdbc.queryForMap("SELECT publish_version, active_slot, active_es_index FROM dws_place_publication_state WHERE singleton_id = 1");
            long currentVer = ((Number) state.get("publish_version")).longValue();
            String activeSlot = String.valueOf(state.get("active_slot")).trim().toUpperCase(Locale.ROOT);
            String prevEsIndex = state.get("active_es_index") != null ? state.get("active_es_index").toString().trim() : "";

            String inactiveSlot = "A".equals(activeSlot) ? "B" : "A";
            String suffix = inactiveSlot.toLowerCase(Locale.ROOT);
            String oldSuffix = activeSlot.toLowerCase(Locale.ROOT);
            long nextVer = currentVer + 1;
            String crossTable = "dws_place_cross_link_slot_" + suffix;
            String viewportTable = "dws_place_viewport_slot_" + suffix;
            String detailTable = "dws_place_detail_slot_" + suffix;
            String newEsIndex = ES_ALIAS + "-v" + nextVer;

            // Step 0: 清空空闲槽
            jdbc.execute("TRUNCATE TABLE " + crossTable);
            jdbc.execute("TRUNCATE TABLE " + viewportTable);
            jdbc.execute("TRUNCATE TABLE " + detailTable);

            Long osmCount = jdbc.queryForObject("SELECT COUNT(*) FROM dwd_place_standard WHERE source_type = 'osm'", Long.class);
            Long geoCount = jdbc.queryForObject("SELECT COUNT(*) FROM dwd_place_standard WHERE source_type = 'geonames'", Long.class);

            // Step 1: Flink 分布式空间关联 -> 空闲关联槽
            String joinJobId = null;
            if (osmCount != null && osmCount > 0 && geoCount != null && geoCount > 0) {
                Map<String, Object> joinSpec = new LinkedHashMap<>();
                joinSpec.put("jobMode", "PLACE_DWS_SPATIAL_JOIN");
                joinSpec.put("jobName", "place-dws-spatial-join-v" + nextVer);
                joinSpec.put("parallelism", parallelism);
                joinSpec.put("jdbcUrl", pgJdbcUrl);
                joinSpec.put("dbUser", pgUser);
                joinSpec.put("dbPass", pgPass);
                joinSpec.put("crossTable", crossTable);

                joinJobId = flinkRestClient.submitJobAsync(objectMapper.writeValueAsString(joinSpec), parallelism);
                jdbc.update("UPDATE task_instance SET flink_job_id = ? WHERE id = ?", joinJobId, instId);
                waitForFlinkJob(joinJobId, "PLACE_DWS_SPATIAL_JOIN");
            }

            // Step 2: 热冷分离双槽构建（详情冷表 + 六分区 GeoHash 物理聚簇热表 + Partial GiST + VACUUM FREEZE ANALYZE）
            buildHotColdSlotsInPg(crossTable, suffix);

            // Step 3: 创建新 ES 物理索引并由 Flink 并行流式写入轻量文档
            createEsPhysicalIndex(newEsIndex);
            Map<String, Object> esSpec = new LinkedHashMap<>();
            esSpec.put("jobMode", "PLACE_DWS_ES_INDEX");
            esSpec.put("jobName", "place-dws-es-index-v" + nextVer);
            esSpec.put("parallelism", parallelism);
            esSpec.put("jdbcUrl", pgJdbcUrl);
            esSpec.put("dbUser", pgUser);
            esSpec.put("dbPass", pgPass);
            esSpec.put("detailTable", detailTable);
            esSpec.put("esBaseUrl", esBaseUrl);
            esSpec.put("esUser", esUser);
            esSpec.put("esPass", esPass);
            esSpec.put("esIndex", newEsIndex);
            esSpec.put("esBatchSize", esBatchSize > 0 ? esBatchSize : 5000);

            String esJobId = flinkRestClient.submitJobAsync(objectMapper.writeValueAsString(esSpec), parallelism);
            jdbc.update("UPDATE task_instance SET flink_job_id = ? WHERE id = ?", esJobId, instId);
            waitForFlinkJob(esJobId, "PLACE_DWS_ES_INDEX");

            updateEsRefreshInterval(newEsIndex, "30s");
            refreshEsIndex(newEsIndex);

            // Step 4: 强守恒核验（DWD - cross_link == detail == viewport == ES）
            long dwdTotal = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM dwd_place_standard", Long.class));
            long crossCount = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM " + crossTable, Long.class));
            long detailCount = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM " + detailTable, Long.class));
            long viewportCount = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM " + viewportTable, Long.class));
            long esCount = queryEsCount(newEsIndex);

            boolean conservationPassed = ((dwdTotal - crossCount) == detailCount)
                    && (detailCount == viewportCount)
                    && (detailCount == esCount);
            Map<String, Object> reconcile = new LinkedHashMap<>();
            reconcile.put("publishVersion", nextVer);
            reconcile.put("targetSlot", inactiveSlot);
            reconcile.put("targetEsIndex", newEsIndex);
            reconcile.put("dwdTotal", dwdTotal);
            reconcile.put("crossLinkCount", crossCount);
            reconcile.put("pgDetailSlotCount", detailCount);
            reconcile.put("pgViewportSlotCount", viewportCount);
            reconcile.put("pgFusedSlotCount", detailCount);
            reconcile.put("esNewIndexCount", esCount);
            reconcile.put("conservationPassed", conservationPassed);
            reconcile.put("spatialJoinJobId", joinJobId);
            reconcile.put("esIndexJobId", esJobId);

            if (!conservationPassed) {
                String msg = String.format("蓝绿发布守恒校验失败: dwd(%d) - cross(%d) != detail(%d) or viewport(%d) or es(%d)",
                        dwdTotal, crossCount, detailCount, viewportCount, esCount);
                jdbc.update("UPDATE task_instance SET status = 'FAILED', error_message = ?, reconcile_json = CAST(? AS JSONB), finished_at = NOW() WHERE id = ?",
                        msg, objectMapper.writeValueAsString(reconcile), instId);
                throw new BusinessException(msg);
            }

            // Step 5: PG 单事务原子切流（三视图 + 跨库状态指针）
            txTemplate.executeWithoutResult(status -> {
                jdbc.execute("CREATE OR REPLACE VIEW v_dws_place_cross_link AS SELECT * FROM " + crossTable);
                jdbc.execute("CREATE OR REPLACE VIEW v_dws_place_viewport AS SELECT * FROM " + viewportTable);
                jdbc.execute("CREATE OR REPLACE VIEW v_dws_place_detail AS SELECT * FROM " + detailTable);
                jdbc.update("""
                        UPDATE dws_place_publication_state
                           SET publish_version   = ?,
                               active_slot       = ?,
                               active_es_index   = ?,
                               dwd_source_count  = ?,
                               cross_link_count  = ?,
                               fused_total_count = ?,
                               published_at      = NOW()
                         WHERE singleton_id = 1
                        """, nextVer, inactiveSlot, newEsIndex, dwdTotal, crossCount, detailCount);
            });

            // Step 6: 清空网关本地 LRU 缓存、切换 ES 别名并回收旧槽与旧 ES 物理索引空间
            gatewayResultCache.clearAll();
            switchEsAlias(prevEsIndex, newEsIndex);
            cleanupOldSlotAndEsIndex(oldSuffix, prevEsIndex, newEsIndex);

            long durationMs = System.currentTimeMillis() - t0;
            jdbc.update("""
                    UPDATE task_instance
                       SET status = 'SUCCESS',
                           input_rows = ?,
                           output_rows = ?,
                           reconcile_json = CAST(? AS JSONB),
                           finished_at = NOW()
                     WHERE id = ?
                    """, dwdTotal, detailCount, objectMapper.writeValueAsString(reconcile), instId);

            reconcile.put("instanceId", instId);
            reconcile.put("durationMs", durationMs);
            reconcile.put("status", "SUCCESS");
            if (canvasNodes != null) {
                for (DagModels.DagNode n : canvasNodes) {
                    long outRows = switch (n.id()) {
                        case "dwd_all" -> dwdTotal;
                        case "osm_filter" -> osmCount != null ? osmCount : 0L;
                        case "geo_filter" -> geoCount != null ? geoCount : 0L;
                        case "sp_join" -> crossCount;
                        case "pg_slot" -> detailCount;
                        case "es_idx" -> esCount;
                        default -> detailCount;
                    };
                    jdbc.update(
                            "UPDATE task_node_log SET status='SUCCESS', in_rows=?, out_rows=?, log_text=?, finished_at=NOW() WHERE instance_id=? AND node_id=?",
                            dwdTotal, outRows, "蓝绿发布 v" + nextVer + " (Slot " + inactiveSlot + " / " + newEsIndex + ") 成功, out=" + outRows, instId, n.id());
                }
            }
            return reconcile;
        } catch (BusinessException be) {
            jdbc.update("UPDATE task_instance SET status = 'FAILED', error_message = ?, finished_at = NOW() WHERE id = ? AND status = 'RUNNING'",
                    be.getMessage(), instId);
            if (canvasNodes != null) {
                jdbc.update("UPDATE task_node_log SET status = 'FAILED', error_detail = ?, finished_at = NOW() WHERE instance_id = ?",
                        be.getMessage(), instId);
            }
            throw be;
        } catch (Exception e) {
            jdbc.update("UPDATE task_instance SET status = 'FAILED', error_message = ?, finished_at = NOW() WHERE id = ?",
                    e.getMessage(), instId);
            if (canvasNodes != null) {
                jdbc.update("UPDATE task_node_log SET status = 'FAILED', error_detail = ?, finished_at = NOW() WHERE instance_id = ?",
                        e.getMessage(), instId);
            }
            throw new BusinessException("蓝绿发布执行失败: " + e.getMessage());
        }
    }

    private void buildHotColdSlotsInPg(String crossTable, String suffix) {
        String viewportTable = "dws_place_viewport_slot_" + suffix;
        String detailTable = "dws_place_detail_slot_" + suffix;

        txTemplate.executeWithoutResult(status -> {
            jdbc.execute("""
                    INSERT INTO dim_place_category_dict (category_group, category_name)
                    SELECT DISTINCT category_group, category_name
                    FROM dwd_place_standard
                    WHERE category_group IS NOT NULL AND category_name IS NOT NULL
                    ON CONFLICT (category_group, category_name) DO NOTHING
                    """);

            for (int t = 1; t <= 6; t++) {
                jdbc.execute("DROP INDEX IF EXISTS idx_vp_" + suffix + "_t" + t + "_geom");
            }

            // 2A. 融合记录写入详情冷表
            String insertFusedDetailSql = String.format("""
                    INSERT INTO %s (
                        id, display_tier, object_status, source_mode, is_fused, geom_kind, category_id,
                        population, elevation,
                        bbox_min_lon, bbox_min_lat, bbox_max_lon, bbox_max_lat,
                        display_name, name_zh, primary_name, aliases,
                        category_code, country_code, admin1_code, admin2_code,
                        linked_sources, geom_full, updated_at
                    )
                    SELECT
                        md5('fused:' || o.std_id::text || ':' || g.std_id::text)::uuid AS id,
                        LEAST(o.display_tier, g.display_tier) AS display_tier,
                        CASE o.object_status WHEN 'active' THEN 1 WHEN 'historical' THEN 2 WHEN 'abandoned' THEN 3 WHEN 'destroyed' THEN 4 ELSE 1 END,
                        1,
                        TRUE,
                        CASE o.geom_kind WHEN 'point' THEN 1 WHEN 'line' THEN 2 ELSE 3 END,
                        c.category_id,
                        COALESCE(g.population, o.population),
                        COALESCE(g.elevation, o.elevation),
                        ST_XMin(o.geom), ST_YMin(o.geom), ST_XMax(o.geom), ST_YMax(o.geom),
                        COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, ''), o.display_name),
                        COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, '')),
                        COALESCE(NULLIF(g.primary_name, ''), o.primary_name),
                        COALESCE(
                            (SELECT jsonb_agg(DISTINCT elem)
                             FROM (
                                 SELECT jsonb_array_elements_text(o.aliases) AS elem
                                 UNION SELECT jsonb_array_elements_text(g.aliases) AS elem
                                 UNION SELECT o.primary_name WHERE o.primary_name IS NOT NULL AND o.primary_name <> ''
                                 UNION SELECT g.primary_name WHERE g.primary_name IS NOT NULL AND g.primary_name <> ''
                                 UNION SELECT o.name_zh WHERE o.name_zh IS NOT NULL AND o.name_zh <> ''
                                 UNION SELECT g.name_zh WHERE g.name_zh IS NOT NULL AND g.name_zh <> ''
                             ) u
                             WHERE elem IS NOT NULL AND elem <> ''
                               AND elem <> COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, ''), o.display_name)
                            ),
                            '[]'::jsonb
                        ),
                        CASE WHEN o.category_code LIKE 'unspecified_%%' AND g.category_code NOT LIKE 'unspecified_%%' THEN g.category_code ELSE o.category_code END,
                        COALESCE(g.country_code, o.country_code),
                        COALESCE(g.admin1_code, o.admin1_code),
                        COALESCE(g.admin2_code, o.admin2_code),
                        jsonb_build_object(
                            'osm', jsonb_build_object('stdId', o.std_id::text, 'sourceId', o.source_id, 'rawCategory', o.raw_category, 'geomKind', o.geom_kind),
                            'geonames', jsonb_build_object('stdId', g.std_id::text, 'sourceId', g.source_id, 'rawCategory', g.raw_category, 'countryCode', g.country_code),
                            'matchScore', l.match_score, 'distanceMeters', l.distance_meters, 'matchedName', l.matched_name
                        ),
                        o.geom, NOW()
                    FROM %s l
                    JOIN dwd_place_standard o ON o.std_id = l.osm_std_id
                    JOIN dwd_place_standard g ON g.std_id = l.geonames_std_id
                    JOIN dim_place_category_dict c
                      ON c.category_group = o.category_group
                     AND c.category_name = CASE WHEN o.category_code LIKE 'unspecified_%%' AND g.category_code NOT LIKE 'unspecified_%%' THEN g.category_name ELSE o.category_name END
                    """, detailTable, crossTable);
            jdbc.execute(insertFusedDetailSql);

            // 2B. 未匹配单源记录写入详情冷表
            String insertUnmatchedDetailSql = String.format("""
                    INSERT INTO %s (
                        id, display_tier, object_status, source_mode, is_fused, geom_kind, category_id,
                        population, elevation,
                        bbox_min_lon, bbox_min_lat, bbox_max_lon, bbox_max_lat,
                        display_name, name_zh, primary_name, aliases,
                        category_code, country_code, admin1_code, admin2_code,
                        linked_sources, geom_full, updated_at
                    )
                    SELECT
                        d.std_id,
                        d.display_tier,
                        CASE d.object_status WHEN 'active' THEN 1 WHEN 'historical' THEN 2 WHEN 'abandoned' THEN 3 WHEN 'destroyed' THEN 4 ELSE 1 END,
                        CASE d.source_type WHEN 'geonames' THEN 2 WHEN 'osm' THEN 3 ELSE 4 END,
                        FALSE,
                        CASE d.geom_kind WHEN 'point' THEN 1 WHEN 'line' THEN 2 ELSE 3 END,
                        c.category_id,
                        d.population, d.elevation,
                        ST_XMin(d.geom), ST_YMin(d.geom), ST_XMax(d.geom), ST_YMax(d.geom),
                        d.display_name, d.name_zh, d.primary_name, d.aliases,
                        d.category_code, d.country_code, d.admin1_code, d.admin2_code,
                        jsonb_build_object(d.source_type, jsonb_build_object('stdId', d.std_id::text, 'sourceId', d.source_id, 'rawCategory', d.raw_category, 'geomKind', d.geom_kind)),
                        d.geom, NOW()
                    FROM dwd_place_standard d
                    JOIN dim_place_category_dict c ON c.category_group = d.category_group AND c.category_name = d.category_name
                    LEFT JOIN %s lo ON lo.osm_std_id = d.std_id
                    LEFT JOIN %s lg ON lg.geonames_std_id = d.std_id
                    WHERE lo.osm_std_id IS NULL AND lg.geonames_std_id IS NULL
                    """, detailTable, crossTable, crossTable);
            jdbc.execute(insertUnmatchedDetailSql);

            // 2C. 按 display_tier 1..6 逐分区按 GeoHash-6 + population 物理聚簇写入视窗热表
            for (int t = 1; t <= 6; t++) {
                String partTable = viewportTable + "_t" + t;
                String insertViewportSql = String.format("""
                        INSERT INTO %s (
                            id, display_tier, object_status, source_mode, is_fused,
                            geom_kind, category_id, population, display_name, geom_simplified
                        )
                        SELECT id, display_tier, object_status, source_mode, is_fused,
                               geom_kind, category_id, population, display_name, geom_simplified
                        FROM (
                            SELECT
                                d.id, d.display_tier, d.object_status, d.source_mode, d.is_fused,
                                d.geom_kind, d.category_id, d.population, d.display_name,
                                o.geom_simplified
                            FROM %s d
                            JOIN dwd_place_standard o
                              ON o.std_id = COALESCE(
                                  NULLIF(d.linked_sources->'osm'->>'stdId', '')::uuid,
                                  d.id
                              )
                            WHERE d.display_tier = %d
                        ) sub
                        ORDER BY ST_GeoHash(ST_PointOnSurface(sub.geom_simplified), 6), sub.population DESC NULLS LAST
                        """, partTable, detailTable, t);
                jdbc.execute(insertViewportSql);
            }

            // 2D. 重建 6 个分区活跃态 Partial GiST 索引
            for (int t = 1; t <= 6; t++) {
                jdbc.execute(String.format(
                        "CREATE INDEX idx_vp_%s_t%d_geom ON %s_t%d USING gist (geom_simplified) WITH (fillfactor = 100) WHERE object_status = 1",
                        suffix, t, viewportTable, t));
            }
        });

        jdbc.execute("VACUUM (FREEZE, ANALYZE) " + crossTable);
        jdbc.execute("VACUUM (FREEZE, ANALYZE) " + detailTable);
        for (int t = 1; t <= 6; t++) {
            jdbc.execute("VACUUM (FREEZE, ANALYZE) " + viewportTable + "_t" + t);
        }
        jdbc.execute("ANALYZE " + viewportTable);
    }

    private void cleanupOldSlotAndEsIndex(String oldSuffix, String prevEsIndex, String newEsIndex) {
        try {
            jdbc.execute("TRUNCATE TABLE dws_place_cross_link_slot_" + oldSuffix);
            jdbc.execute("TRUNCATE TABLE dws_place_viewport_slot_" + oldSuffix);
            jdbc.execute("TRUNCATE TABLE dws_place_detail_slot_" + oldSuffix);
            log.info("Cleaned up old inactive slot '{}'.", oldSuffix);
        } catch (Exception e) {
            log.warn("Failed to truncate old inactive slot '{}': {}", oldSuffix, e.getMessage());
        }
        if (prevEsIndex != null && !prevEsIndex.isBlank() && !prevEsIndex.equals(newEsIndex)) {
            try {
                HttpResponse<String> resp = httpClient.send(
                        esReq("/" + prevEsIndex, Duration.ofSeconds(30)).DELETE().build(),
                        HttpResponse.BodyHandlers.ofString());
                log.info("Deleted previous ES physical index '{}' (status={}).", prevEsIndex, resp.statusCode());
            } catch (Exception e) {
                log.warn("Failed to delete previous ES index '{}': {}", prevEsIndex, e.getMessage());
            }
        }
    }

    private void waitForFlinkJob(String jobId, String label) throws Exception {
        while (true) {
            FlinkRestClient.JobStatus st = flinkRestClient.queryJobStatus(jobId);
            if ("FINISHED".equals(st.state())) {
                return;
            }
            if ("FAILED".equals(st.state()) || "CANCELED".equals(st.state())) {
                throw new BusinessException("Flink 作业 " + label + " (" + jobId + ") 失败: " + st.failureCause());
            }
            Thread.sleep(1000L);
        }
    }

    private HttpRequest.Builder esReq(String path, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(esBaseUrl + path)).timeout(timeout);
        if (esAuthHeader != null) b.header("Authorization", esAuthHeader);
        return b;
    }

    private void createEsPhysicalIndex(String indexName) throws Exception {
        httpClient.send(esReq("/" + indexName, Duration.ofSeconds(30)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> resp = httpClient.send(
                esReq("/" + indexName, Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(ES_INDEX_TEMPLATE))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("创建 ES 物理索引失败 (" + resp.statusCode() + "): " + resp.body());
        }
    }

    private void updateEsRefreshInterval(String indexName, String interval) throws Exception {
        String body = "{\"index\":{\"refresh_interval\":\"" + interval + "\"}}";
        HttpResponse<String> resp = httpClient.send(
                esReq("/" + indexName + "/_settings", Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("恢复 ES refresh_interval 失败: " + resp.body());
        }
    }

    private void refreshEsIndex(String indexName) throws Exception {
        HttpResponse<String> resp = httpClient.send(
                esReq("/" + indexName + "/_refresh", Duration.ofSeconds(60))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("ES _refresh 失败: " + resp.body());
        }
    }

    private long queryEsCount(String indexName) throws Exception {
        HttpResponse<String> resp = httpClient.send(
                esReq("/" + indexName + "/_count", Duration.ofSeconds(30))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("查询 ES _count 失败: " + resp.body());
        }
        return objectMapper.readTree(resp.body()).path("count").asLong(-1L);
    }

    private void switchEsAlias(String oldIndex, String newIndex) throws Exception {
        List<Map<String, Object>> actions = new ArrayList<>();
        actions.add(Map.of("remove", Map.of("index", "*", "alias", ES_ALIAS)));
        actions.add(Map.of("add", Map.of("index", newIndex, "alias", ES_ALIAS)));
        HttpResponse<String> resp = httpClient.send(
                esReq("/_aliases", Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of("actions", actions))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new BusinessException("切换 ES 别名失败: " + resp.body());
        }
    }

    private long queryDefaultPgDatasourceId() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM ds_datasource WHERE ds_type = 'POSTGRESQL' ORDER BY id ASC LIMIT 1", Long.class);
        return ids.isEmpty() ? 1L : ids.get(0);
    }

    private long queryDefaultEsDatasourceId() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM ds_datasource WHERE UPPER(ds_type) IN ('ES', 'ELASTICSEARCH') ORDER BY id ASC LIMIT 1", Long.class);
        return ids.isEmpty() ? 1L : ids.get(0);
    }

    private Long findPipelineIdByPrefix(String prefix) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM etl_pipeline WHERE name LIKE ? ORDER BY id ASC LIMIT 1", Long.class, prefix + "%");
        return ids.isEmpty() ? null : ids.get(0);
    }

    private static Long toLong(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        return Long.parseLong(o.toString().trim());
    }

    private static final String ES_INDEX_TEMPLATE = """
            {
              "settings": {
                "number_of_shards": 3,
                "number_of_replicas": 0,
                "refresh_interval": "-1",
                "index.max_ngram_diff": 10,
                "analysis": {
                  "tokenizer": {
                    "place_ngram": { "type": "ngram", "min_gram": 2, "max_gram": 12 }
                  },
                  "normalizer": {
                    "place_lowercase": { "type": "custom", "filter": ["lowercase"] }
                  },
                  "filter": {
                    "place_pinyin": {
                      "type": "pinyin",
                      "keep_first_letter": true,
                      "keep_separate_first_letter": false,
                      "keep_full_pinyin": false,
                      "keep_joined_full_pinyin": true,
                      "keep_original": true,
                      "limit_first_letter_length": 16,
                      "lowercase": true
                    }
                  },
                  "analyzer": {
                    "place_pinyin_index": {
                      "tokenizer": "ik_max_word",
                      "filter": ["lowercase", "place_pinyin"]
                    },
                    "place_contains": {
                      "tokenizer": "place_ngram",
                      "filter": ["lowercase"]
                    }
                  }
                }
              },
              "mappings": {
                "properties": {
                  "id":            { "type": "keyword" },
                  "displayName":   {
                    "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart",
                    "fields": {
                      "keyword":  { "type": "keyword", "normalizer": "place_lowercase" },
                      "pinyin":   { "type": "text", "analyzer": "place_pinyin_index", "search_analyzer": "standard" },
                      "contains": { "type": "text", "analyzer": "place_contains", "search_analyzer": "standard" }
                    }
                  },
                  "primaryName":   { "type": "text", "analyzer": "standard", "fields": { "keyword": { "type": "keyword", "normalizer": "place_lowercase" } } },
                  "aliases":       {
                    "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart",
                    "fields": {
                      "keyword":  { "type": "keyword", "normalizer": "place_lowercase" },
                      "pinyin":   { "type": "text", "analyzer": "place_pinyin_index", "search_analyzer": "standard" },
                      "contains": { "type": "text", "analyzer": "place_contains", "search_analyzer": "standard" }
                    }
                  },
                  "categoryGroup": { "type": "keyword" },
                  "categoryCode":  { "type": "keyword" },
                  "categoryName":  { "type": "keyword" },
                  "objectStatus":  { "type": "keyword" },
                  "sourceMode":    { "type": "keyword" },
                  "isFused":       { "type": "boolean" },
                  "geomKind":      { "type": "keyword" },
                  "displayTier":   { "type": "integer" },
                  "countryCode":   { "type": "keyword" },
                  "bboxMinLon":    { "type": "double" },
                  "bboxMinLat":    { "type": "double" },
                  "bboxMaxLon":    { "type": "double" },
                  "bboxMaxLat":    { "type": "double" }
                }
              }
            }
            """;
}
