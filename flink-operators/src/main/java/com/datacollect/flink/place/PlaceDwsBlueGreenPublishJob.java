package com.datacollect.flink.place;

import com.datacollect.flink.GenericRow;
import com.datacollect.flink.io.EsStreamingBulkSink;
import com.datacollect.flink.io.PostgresCopyUpsertSink;
import com.datacollect.flink.io.PostgresTableSource;
import com.datacollect.flink.spatial.DistributedSpatialJoinExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.RuntimeExecutionMode;
import org.apache.flink.api.common.functions.RichMapFunction;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.*;

/**
 * 流水线 2 (DWD -> DWS 蓝绿双槽 + ES 物理索引原子发布)：
 * 1. 读取 dws_place_publication_state 确定空闲槽 (A/B) 与下一版本号，TRUNCATE 空闲槽；
 * 2. Flink 分布式空间关联 (严格同级 GeoHash-5 + 连通分量二分图全局最优 1:1 消歧) 写入空闲关联槽；
 * 3. 互补合并写入空闲融合槽并 ANALYZE；
 * 4. Flink 轻量流式 Bulk 写入新 ES 物理索引 place-fused-search-v{N} (不含几何顶点，启用 analysis-ik + analysis-pinyin)；
 * 5. 强守恒核验：dwd_total - cross_link == fused_slot == es_new_index_count；
 * 6. 单事务原子切换 v_dws_place_cross_link、v_dws_place_fused 与 dws_place_publication_state，并更新 ES 别名 place-fused-search。
 */
public final class PlaceDwsBlueGreenPublishJob {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ES_ALIAS = "place-fused-search";

    private PlaceDwsBlueGreenPublishJob() {}

    public static void buildSpatialJoinOnly(StreamExecutionEnvironment env, JsonNode spec) {
        String jdbcUrl = spec.path("jdbcUrl").asText();
        String dbUser = spec.path("dbUser").asText();
        String dbPass = spec.path("dbPass").asText();
        String crossTable = spec.path("crossTable").asText("dws_place_cross_link_slot_b");

        String osmSql = """
                SELECT std_id::text AS std_id, source_id, name_zh, primary_name, display_name,
                       aliases::text AS aliases, category_group, category_code, object_status,
                       country_code, match_max_dist_m, ST_AsBinary(geom_simplified) AS geom_simplified
                FROM dwd_place_standard
                WHERE source_type = 'osm'
                """;
        String geoSql = """
                WITH osm_boxes AS (
                    SELECT ST_SetSRID(ST_Expand(ST_Extent(geom_simplified), 0.1), 4326) AS box
                    FROM dwd_place_standard
                    WHERE source_type = 'osm'
                    GROUP BY COALESCE(country_code, 'UNKNOWN')
                )
                SELECT g.std_id::text AS std_id, g.source_id, g.name_zh, g.primary_name, g.display_name,
                       g.aliases::text AS aliases, g.category_group, g.category_code, g.object_status,
                       g.country_code, g.match_max_dist_m, ST_AsBinary(g.geom_simplified) AS geom_simplified
                FROM dwd_place_standard g
                WHERE g.source_type = 'geonames'
                  AND EXISTS (
                      SELECT 1 FROM osm_boxes b
                      WHERE g.geom_simplified && b.box
                        AND ST_Intersects(g.geom_simplified, b.box)
                  )
                """;

        DataStream<GenericRow> left = env.fromData(1).setParallelism(1)
                .flatMap(new PostgresTableSource("osm_dwd_src", jdbcUrl, dbUser, dbPass, osmSql, 5000))
                .name("osm_dwd_src:table_input").setParallelism(1);
        DataStream<GenericRow> right = env.fromData(1).setParallelism(1)
                .flatMap(new PostgresTableSource("geo_dwd_src", jdbcUrl, dbUser, dbPass, geoSql, 5000))
                .name("geo_dwd_src:table_input").setParallelism(1);

        var joinSpec = new com.datacollect.flink.spatial.SpatialMatch.JoinSpec(
                "place_spatial_join",
                "std_id", "std_id",
                "geom_simplified", "geom_simplified",
                "match_max_dist_m",
                5,
                "category_group=category_group,object_status=object_status",
                "NORMALIZED_NAME_INTERSECT",
                true
        );

        DataStream<GenericRow> links = DistributedSpatialJoinExecutor.execute(left, right, joinSpec)
                .map(row -> {
                    String leftStdId = String.valueOf(row.get("left_std_id"));
                    String rightStdId = String.valueOf(row.get("right_std_id"));
                    return new GenericRow()
                            .put("link_id", PlaceDwdPipelineJob.deterministicUuid("link:" + leftStdId + ":" + rightStdId))
                            .put("osm_std_id", UUID.fromString(leftStdId))
                            .put("geonames_std_id", UUID.fromString(rightStdId))
                            .put("osm_source_id", String.valueOf(row.get("left_source_id")))
                            .put("geonames_source_id", String.valueOf(row.get("right_source_id")))
                            .put("category_group", String.valueOf(row.get("left_category_group")))
                            .put("matched_name", String.valueOf(row.get("matched_name")))
                            .put("distance_meters", ((Number) row.get("distance_meters")).doubleValue())
                            .put("match_score", ((Number) row.get("match_score")).doubleValue());
                }).name("format_cross_link");

        links.addSink(new PostgresCopyUpsertSink(
                "cross_link_sink", jdbcUrl, dbUser, dbPass, crossTable,
                "APPEND", "", "", "", 5000
        )).name("cross_link_sink:table_output");
    }

    public static void buildEsIndexOnly(StreamExecutionEnvironment env, JsonNode spec) {
        String jdbcUrl = spec.path("jdbcUrl").asText();
        String dbUser = spec.path("dbUser").asText();
        String dbPass = spec.path("dbPass").asText();
        String detailTable = spec.path("detailTable").asText(
                spec.path("fusedTable").asText("dws_place_detail_slot_b"));
        String esBaseUrl = spec.path("esBaseUrl").asText("http://dc-elasticsearch:9200").replaceAll("/+$", "");
        String esUser = spec.path("esUser").asText("");
        String esPass = spec.path("esPass").asText("");
        String newEsIndex = spec.path("esIndex").asText("place-fused-search-v1");
        int esBatchSize = spec.path("esBatchSize").asInt(5000);

        String esReadSql = String.format("""
                SELECT d.id::text AS id,
                       d.display_name AS "displayName",
                       d.primary_name AS "primaryName",
                       d.aliases::text AS aliases_json,
                       c.category_group AS "categoryGroup",
                       d.category_code AS "categoryCode",
                       c.category_name AS "categoryName",
                       CASE d.object_status WHEN 1 THEN 'active' WHEN 2 THEN 'historical' WHEN 3 THEN 'abandoned' WHEN 4 THEN 'destroyed' ELSE 'active' END AS "objectStatus",
                       CASE d.source_mode WHEN 1 THEN 'fused' WHEN 2 THEN 'geonames' WHEN 3 THEN 'osm' ELSE 'manual' END AS "sourceMode",
                       d.is_fused AS "isFused",
                       CASE d.geom_kind WHEN 1 THEN 'point' WHEN 2 THEN 'line' ELSE 'area' END AS "geomKind",
                       d.display_tier AS "displayTier",
                       d.country_code AS "countryCode",
                       d.bbox_min_lon AS "bboxMinLon",
                       d.bbox_min_lat AS "bboxMinLat",
                       d.bbox_max_lon AS "bboxMaxLon",
                       d.bbox_max_lat AS "bboxMaxLat"
                FROM %s d
                JOIN dim_place_category_dict c ON c.category_id = d.category_id
                """, detailTable);

        DataStream<GenericRow> esDocs = env.fromData(1).setParallelism(1)
                .flatMap(new PostgresTableSource("fused_slot_src", jdbcUrl, dbUser, dbPass, esReadSql, 10000))
                .name("fused_slot_src:table_input").setParallelism(1)
                .rebalance()
                .map(new RichMapFunction<GenericRow, GenericRow>() {
                    private transient ObjectMapper mapper;
                    @Override public void open(Configuration parameters) { this.mapper = new ObjectMapper(); }
                    @Override public GenericRow map(GenericRow row) {
                        Object rawAliases = row.getFields().remove("aliases_json");
                        List<String> aliasList = new ArrayList<>();
                        if (rawAliases != null) {
                            try {
                                JsonNode arr = mapper.readTree(rawAliases.toString());
                                if (arr.isArray()) {
                                    for (JsonNode n : arr) {
                                        String t = n.asText("").trim();
                                        if (!t.isEmpty()) aliasList.add(t);
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                        row.put("aliases", aliasList);
                        return row;
                    }
                }).name("format_es_doc");

        esDocs.addSink(new EsStreamingBulkSink(
                "es_fused_sink", esBaseUrl, esUser, esPass, newEsIndex, "id", esBatchSize, ""
        )).name("es_fused_sink:es_output");
    }

    public static void execute(JsonNode spec) throws Exception {
        String jobName = spec.path("jobName").asText("place-dws-blue-green-publish");
        int parallelism = spec.path("parallelism").asInt(4);
        String jdbcUrl = spec.path("jdbcUrl").asText();
        String dbUser = spec.path("dbUser").asText();
        String dbPass = spec.path("dbPass").asText();
        String esBaseUrl = spec.path("esBaseUrl").asText("http://dc-elasticsearch:9200").replaceAll("/+$", "");
        String esUser = spec.path("esUser").asText("");
        String esPass = spec.path("esPass").asText("");
        int esBatchSize = spec.path("esBatchSize").asInt(5000);

        Class.forName("org.postgresql.Driver");
        String activeSlot;
        long currentVersion;
        String prevEsIndex;
        long osmCount;
        long geoCount;
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
             Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT publish_version, active_slot, active_es_index FROM dws_place_publication_state WHERE singleton_id = 1")) {
                if (!rs.next()) {
                    throw new IllegalStateException("dws_place_publication_state singleton row missing");
                }
                currentVersion = rs.getLong(1);
                activeSlot = rs.getString(2).trim().toUpperCase(Locale.ROOT);
                prevEsIndex = rs.getString(3) != null ? rs.getString(3).trim() : "";
            }
            osmCount = queryLong(st, "SELECT COUNT(*) FROM dwd_place_standard WHERE source_type = 'osm'");
            geoCount = queryLong(st, "SELECT COUNT(*) FROM dwd_place_standard WHERE source_type = 'geonames'");
        }

        String inactiveSlot = "A".equals(activeSlot) ? "B" : "A";
        String suffix = inactiveSlot.toLowerCase(Locale.ROOT);
        String oldSuffix = activeSlot.toLowerCase(Locale.ROOT);
        long nextVersion = currentVersion + 1;
        String crossTable = "dws_place_cross_link_slot_" + suffix;
        String viewportTable = "dws_place_viewport_slot_" + suffix;
        String detailTable = "dws_place_detail_slot_" + suffix;
        String newEsIndex = ES_ALIAS + "-v" + nextVersion;

        // Step 0: 清空空闲槽
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE " + crossTable);
            st.execute("TRUNCATE TABLE " + viewportTable);
            st.execute("TRUNCATE TABLE " + detailTable);
        }

        // Step 1: Flink 分布式跨源空间关联 -> 空闲关联槽
        if (osmCount > 0 && geoCount > 0) {
            StreamExecutionEnvironment env1 = StreamExecutionEnvironment.getExecutionEnvironment();
            env1.setRuntimeMode(RuntimeExecutionMode.BATCH);
            env1.setParallelism(parallelism);

            String osmSql = """
                    SELECT std_id::text AS std_id, source_id, name_zh, primary_name, display_name,
                           aliases::text AS aliases, category_group, category_code, object_status,
                           country_code, match_max_dist_m, ST_AsBinary(geom_simplified) AS geom_simplified
                    FROM dwd_place_standard
                    WHERE source_type = 'osm'
                    """;
            String geoSql = """
                    WITH osm_boxes AS (
                        SELECT ST_SetSRID(ST_Expand(ST_Extent(geom_simplified), 0.1), 4326) AS box
                        FROM dwd_place_standard
                        WHERE source_type = 'osm'
                        GROUP BY COALESCE(country_code, 'UNKNOWN')
                    )
                    SELECT g.std_id::text AS std_id, g.source_id, g.name_zh, g.primary_name, g.display_name,
                           g.aliases::text AS aliases, g.category_group, g.category_code, g.object_status,
                           g.country_code, g.match_max_dist_m, ST_AsBinary(g.geom_simplified) AS geom_simplified
                    FROM dwd_place_standard g
                    WHERE g.source_type = 'geonames'
                      AND EXISTS (
                          SELECT 1 FROM osm_boxes b
                          WHERE g.geom_simplified && b.box
                            AND ST_Intersects(g.geom_simplified, b.box)
                      )
                    """;

            DataStream<GenericRow> left = env1.fromData(1).setParallelism(1)
                    .flatMap(new PostgresTableSource("osm_dwd_src", jdbcUrl, dbUser, dbPass, osmSql, 5000))
                    .name("osm_dwd_src:table_input").setParallelism(1);
            DataStream<GenericRow> right = env1.fromData(1).setParallelism(1)
                    .flatMap(new PostgresTableSource("geo_dwd_src", jdbcUrl, dbUser, dbPass, geoSql, 5000))
                    .name("geo_dwd_src:table_input").setParallelism(1);

            var joinSpec = new com.datacollect.flink.spatial.SpatialMatch.JoinSpec(
                    "place_spatial_join",
                    "std_id", "std_id",
                    "geom_simplified", "geom_simplified",
                    "match_max_dist_m",
                    5,
                    "category_group=category_group,object_status=object_status",
                    "NORMALIZED_NAME_INTERSECT",
                    true
            );

            DataStream<GenericRow> links = DistributedSpatialJoinExecutor.execute(left, right, joinSpec)
                    .map(row -> {
                        String leftStdId = String.valueOf(row.get("left_std_id"));
                        String rightStdId = String.valueOf(row.get("right_std_id"));
                        return new GenericRow()
                                .put("link_id", PlaceDwdPipelineJob.deterministicUuid("link:" + leftStdId + ":" + rightStdId))
                                .put("osm_std_id", UUID.fromString(leftStdId))
                                .put("geonames_std_id", UUID.fromString(rightStdId))
                                .put("osm_source_id", String.valueOf(row.get("left_source_id")))
                                .put("geonames_source_id", String.valueOf(row.get("right_source_id")))
                                .put("category_group", String.valueOf(row.get("left_category_group")))
                                .put("matched_name", String.valueOf(row.get("matched_name")))
                                .put("distance_meters", ((Number) row.get("distance_meters")).doubleValue())
                                .put("match_score", ((Number) row.get("match_score")).doubleValue());
                    }).name("format_cross_link");

            links.addSink(new PostgresCopyUpsertSink(
                    "cross_link_sink", jdbcUrl, dbUser, dbPass, crossTable,
                    "APPEND", "", "", "", 5000
            )).name("cross_link_sink:table_output");

            env1.execute(jobName + "-spatial-join");
        }

        // Step 2: 同步分类字典 -> 写入详情冷表 -> 按分区 GeoHash 物理聚簇写入热表 -> 重建 Partial GiST -> VACUUM (FREEZE, ANALYZE)
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass)) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        INSERT INTO dim_place_category_dict (category_group, category_name)
                        SELECT DISTINCT category_group, category_name
                        FROM dwd_place_standard
                        WHERE category_group IS NOT NULL AND category_name IS NOT NULL
                        ON CONFLICT (category_group, category_name) DO NOTHING
                        """);

                for (int t = 1; t <= 6; t++) {
                    st.execute("DROP INDEX IF EXISTS idx_vp_" + suffix + "_t" + t + "_geom");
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
                            CASE o.object_status WHEN 'active' THEN 1 WHEN 'historical' THEN 2 WHEN 'abandoned' THEN 3 WHEN 'destroyed' THEN 4 ELSE 1 END AS object_status,
                            1 AS source_mode,
                            TRUE AS is_fused,
                            CASE o.geom_kind WHEN 'point' THEN 1 WHEN 'line' THEN 2 ELSE 3 END AS geom_kind,
                            c.category_id,
                            COALESCE(g.population, o.population) AS population,
                            COALESCE(g.elevation, o.elevation) AS elevation,
                            ST_XMin(o.geom) AS bbox_min_lon,
                            ST_YMin(o.geom) AS bbox_min_lat,
                            ST_XMax(o.geom) AS bbox_max_lon,
                            ST_YMax(o.geom) AS bbox_max_lat,
                            COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, ''), o.display_name) AS display_name,
                            COALESCE(NULLIF(o.name_zh, ''), NULLIF(g.name_zh, '')) AS name_zh,
                            COALESCE(NULLIF(g.primary_name, ''), o.primary_name) AS primary_name,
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
                            ) AS aliases,
                            CASE WHEN o.category_code LIKE 'unspecified_%%' AND g.category_code NOT LIKE 'unspecified_%%' THEN g.category_code ELSE o.category_code END AS category_code,
                            COALESCE(g.country_code, o.country_code) AS country_code,
                            COALESCE(g.admin1_code, o.admin1_code) AS admin1_code,
                            COALESCE(g.admin2_code, o.admin2_code) AS admin2_code,
                            jsonb_build_object(
                                'osm', jsonb_build_object('stdId', o.std_id::text, 'sourceId', o.source_id, 'rawCategory', o.raw_category, 'geomKind', o.geom_kind),
                                'geonames', jsonb_build_object('stdId', g.std_id::text, 'sourceId', g.source_id, 'rawCategory', g.raw_category, 'countryCode', g.country_code),
                                'matchScore', l.match_score,
                                'distanceMeters', l.distance_meters,
                                'matchedName', l.matched_name
                            ) AS linked_sources,
                            o.geom AS geom_full,
                            NOW()
                        FROM %s l
                        JOIN dwd_place_standard o ON o.std_id = l.osm_std_id
                        JOIN dwd_place_standard g ON g.std_id = l.geonames_std_id
                        JOIN dim_place_category_dict c
                          ON c.category_group = o.category_group
                         AND c.category_name = CASE WHEN o.category_code LIKE 'unspecified_%%' AND g.category_code NOT LIKE 'unspecified_%%' THEN g.category_name ELSE o.category_name END
                        """, detailTable, crossTable);
                st.executeUpdate(insertFusedDetailSql);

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
                            d.std_id AS id,
                            d.display_tier,
                            CASE d.object_status WHEN 'active' THEN 1 WHEN 'historical' THEN 2 WHEN 'abandoned' THEN 3 WHEN 'destroyed' THEN 4 ELSE 1 END,
                            CASE d.source_type WHEN 'geonames' THEN 2 WHEN 'osm' THEN 3 ELSE 4 END,
                            FALSE,
                            CASE d.geom_kind WHEN 'point' THEN 1 WHEN 'line' THEN 2 ELSE 3 END,
                            c.category_id,
                            d.population,
                            d.elevation,
                            ST_XMin(d.geom), ST_YMin(d.geom), ST_XMax(d.geom), ST_YMax(d.geom),
                            d.display_name, d.name_zh, d.primary_name, d.aliases,
                            d.category_code, d.country_code, d.admin1_code, d.admin2_code,
                            jsonb_build_object(
                                d.source_type, jsonb_build_object('stdId', d.std_id::text, 'sourceId', d.source_id, 'rawCategory', d.raw_category, 'geomKind', d.geom_kind)
                            ),
                            d.geom,
                            NOW()
                        FROM dwd_place_standard d
                        JOIN dim_place_category_dict c ON c.category_group = d.category_group AND c.category_name = d.category_name
                        LEFT JOIN %s lo ON lo.osm_std_id = d.std_id
                        LEFT JOIN %s lg ON lg.geonames_std_id = d.std_id
                        WHERE lo.osm_std_id IS NULL AND lg.geonames_std_id IS NULL
                        """, detailTable, crossTable, crossTable);
                st.executeUpdate(insertUnmatchedDetailSql);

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
                    st.executeUpdate(insertViewportSql);
                }

                // 2D. 重建 6 个分区活跃态 Partial GiST 索引
                for (int t = 1; t <= 6; t++) {
                    st.execute(String.format(
                            "CREATE INDEX idx_vp_%s_t%d_geom ON %s_t%d USING gist (geom_simplified) WITH (fillfactor = 100) WHERE object_status = 1",
                            suffix, t, viewportTable, t));
                }
                conn.commit();
            }
            conn.setAutoCommit(true);
            try (Statement st = conn.createStatement()) {
                st.execute("VACUUM (FREEZE, ANALYZE) " + crossTable);
                st.execute("VACUUM (FREEZE, ANALYZE) " + detailTable);
                for (int t = 1; t <= 6; t++) {
                    st.execute("VACUUM (FREEZE, ANALYZE) " + viewportTable + "_t" + t);
                }
                st.execute("ANALYZE " + viewportTable);
            }
        }

        // Step 3: 创建新 ES 物理索引并由 Flink 并行流式灌入轻量文档 (不含几何顶点)
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        String authHeader = buildAuthHeader(esUser, esPass);
        createEsPhysicalIndex(http, esBaseUrl, authHeader, newEsIndex);

        StreamExecutionEnvironment env2 = StreamExecutionEnvironment.getExecutionEnvironment();
        env2.setRuntimeMode(RuntimeExecutionMode.BATCH);
        env2.setParallelism(parallelism);

        String esReadSql = String.format("""
                SELECT d.id::text AS id,
                       d.display_name AS "displayName",
                       d.primary_name AS "primaryName",
                       d.aliases::text AS aliases_json,
                       c.category_group AS "categoryGroup",
                       d.category_code AS "categoryCode",
                       c.category_name AS "categoryName",
                       CASE d.object_status WHEN 1 THEN 'active' WHEN 2 THEN 'historical' WHEN 3 THEN 'abandoned' WHEN 4 THEN 'destroyed' ELSE 'active' END AS "objectStatus",
                       CASE d.source_mode WHEN 1 THEN 'fused' WHEN 2 THEN 'geonames' WHEN 3 THEN 'osm' ELSE 'manual' END AS "sourceMode",
                       d.is_fused AS "isFused",
                       CASE d.geom_kind WHEN 1 THEN 'point' WHEN 2 THEN 'line' ELSE 'area' END AS "geomKind",
                       d.display_tier AS "displayTier",
                       d.country_code AS "countryCode",
                       d.bbox_min_lon AS "bboxMinLon",
                       d.bbox_min_lat AS "bboxMinLat",
                       d.bbox_max_lon AS "bboxMaxLon",
                       d.bbox_max_lat AS "bboxMaxLat"
                FROM %s d
                JOIN dim_place_category_dict c ON c.category_id = d.category_id
                """, detailTable);

        DataStream<GenericRow> esDocs = env2.fromData(1).setParallelism(1)
                .flatMap(new PostgresTableSource("fused_slot_src", jdbcUrl, dbUser, dbPass, esReadSql, 10000))
                .name("fused_slot_src:table_input").setParallelism(1)
                .rebalance()
                .map(new RichMapFunction<GenericRow, GenericRow>() {
                    private transient ObjectMapper mapper;
                    @Override public void open(Configuration parameters) { this.mapper = new ObjectMapper(); }
                    @Override public GenericRow map(GenericRow row) {
                        Object rawAliases = row.getFields().remove("aliases_json");
                        List<String> aliasList = new ArrayList<>();
                        if (rawAliases != null) {
                            try {
                                JsonNode arr = mapper.readTree(rawAliases.toString());
                                if (arr.isArray()) {
                                    for (JsonNode n : arr) {
                                        String t = n.asText("").trim();
                                        if (!t.isEmpty()) aliasList.add(t);
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                        row.put("aliases", aliasList);
                        return row;
                    }
                }).name("format_es_doc");

        esDocs.addSink(new EsStreamingBulkSink(
                "es_fused_sink", esBaseUrl, esUser, esPass, newEsIndex, "id", esBatchSize, ""
        )).name("es_fused_sink:es_output");

        env2.execute(jobName + "-es-index");

        // 恢复 ES refresh_interval 并强制 refresh
        updateEsRefreshInterval(http, esBaseUrl, authHeader, newEsIndex, "30s");
        refreshEsIndex(http, esBaseUrl, authHeader, newEsIndex);

        // Step 4: 跨库强守恒对账校验
        long dwdTotal;
        long crossCount;
        long detailCount;
        long viewportCount;
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
             Statement st = conn.createStatement()) {
            dwdTotal = queryLong(st, "SELECT COUNT(*) FROM dwd_place_standard");
            crossCount = queryLong(st, "SELECT COUNT(*) FROM " + crossTable);
            detailCount = queryLong(st, "SELECT COUNT(*) FROM " + detailTable);
            viewportCount = queryLong(st, "SELECT COUNT(*) FROM " + viewportTable);
        }
        long esCount = queryEsCount(http, esBaseUrl, authHeader, newEsIndex);

        if ((dwdTotal - crossCount) != detailCount || detailCount != viewportCount || detailCount != esCount) {
            throw new IllegalStateException(String.format(
                    "Blue-Green conservation check FAILED! dwdTotal=%d, crossLink=%d, expectedFused=%d, detailSlot=%d, viewportSlot=%d, esNewIndex(%s)=%d. Active views untouched.",
                    dwdTotal, crossCount, (dwdTotal - crossCount), detailCount, viewportCount, newEsIndex, esCount));
        }

        // Step 5: PG 单事务原子切流 (三视图 + 跨库状态指针)
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass)) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE OR REPLACE VIEW v_dws_place_cross_link AS SELECT * FROM " + crossTable);
                st.execute("CREATE OR REPLACE VIEW v_dws_place_viewport AS SELECT * FROM " + viewportTable);
                st.execute("CREATE OR REPLACE VIEW v_dws_place_detail AS SELECT * FROM " + detailTable);
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dws_place_publication_state
                       SET publish_version   = ?,
                           active_slot       = ?,
                           active_es_index   = ?,
                           dwd_source_count  = ?,
                           cross_link_count  = ?,
                           fused_total_count = ?,
                           published_at      = NOW()
                     WHERE singleton_id = 1
                    """)) {
                ps.setLong(1, nextVersion);
                ps.setString(2, inactiveSlot);
                ps.setString(3, newEsIndex);
                ps.setLong(4, dwdTotal);
                ps.setLong(5, crossCount);
                ps.setLong(6, detailCount);
                ps.executeUpdate();
            }
            conn.commit();
        }

        // Step 6: 同步更新 ES 别名并清理旧槽与旧 ES 索引
        switchEsAlias(http, esBaseUrl, authHeader, ES_ALIAS, prevEsIndex, newEsIndex);
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE dws_place_cross_link_slot_" + oldSuffix);
            st.execute("TRUNCATE TABLE dws_place_viewport_slot_" + oldSuffix);
            st.execute("TRUNCATE TABLE dws_place_detail_slot_" + oldSuffix);
        } catch (Exception ignored) {}
        if (!prevEsIndex.isBlank() && !prevEsIndex.equals(newEsIndex)) {
            try {
                http.send(esReq(esBaseUrl, authHeader, "/" + prevEsIndex).DELETE().build(), HttpResponse.BodyHandlers.ofString());
            } catch (Exception ignored) {}
        }
    }

    private static long queryLong(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static String buildAuthHeader(String user, String pass) {
        if (user == null || user.isBlank()) return null;
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + (pass == null ? "" : pass)).getBytes(StandardCharsets.UTF_8));
    }

    private static HttpRequest.Builder esReq(String baseUrl, String authHeader, String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(60));
        if (authHeader != null) b.header("Authorization", authHeader);
        return b;
    }

    private static void createEsPhysicalIndex(HttpClient http, String baseUrl, String authHeader, String indexName) throws Exception {
        // 如存在同名残留物理索引先删除
        http.send(esReq(baseUrl, authHeader, "/" + indexName).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> resp = http.send(
                esReq(baseUrl, authHeader, "/" + indexName)
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(ES_INDEX_TEMPLATE))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Create ES physical index " + indexName + " failed (" + resp.statusCode() + "): " + resp.body());
        }
    }

    private static void updateEsRefreshInterval(HttpClient http, String baseUrl, String authHeader, String indexName, String interval) throws Exception {
        String body = "{\"index\":{\"refresh_interval\":\"" + interval + "\"}}";
        HttpResponse<String> resp = http.send(
                esReq(baseUrl, authHeader, "/" + indexName + "/_settings")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Update refresh_interval failed (" + resp.statusCode() + "): " + resp.body());
        }
    }

    private static void refreshEsIndex(HttpClient http, String baseUrl, String authHeader, String indexName) throws Exception {
        HttpResponse<String> resp = http.send(
                esReq(baseUrl, authHeader, "/" + indexName + "/_refresh").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Refresh ES index failed (" + resp.statusCode() + "): " + resp.body());
        }
    }

    private static long queryEsCount(HttpClient http, String baseUrl, String authHeader, String indexName) throws Exception {
        HttpResponse<String> resp = http.send(
                esReq(baseUrl, authHeader, "/" + indexName + "/_count").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Query ES count failed (" + resp.statusCode() + "): " + resp.body());
        }
        return MAPPER.readTree(resp.body()).path("count").asLong(-1L);
    }

    private static void switchEsAlias(HttpClient http, String baseUrl, String authHeader, String alias, String oldIndex, String newIndex) throws Exception {
        List<Map<String, Object>> actions = new ArrayList<>();
        actions.add(Map.of("remove", Map.of("index", "*", "alias", alias)));
        actions.add(Map.of("add", Map.of("index", newIndex, "alias", alias)));
        String payload = MAPPER.writeValueAsString(Map.of("actions", actions));
        HttpResponse<String> resp = http.send(
                esReq(baseUrl, authHeader, "/_aliases")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Switch ES alias failed (" + resp.statusCode() + "): " + resp.body());
        }
    }

    public static final String ES_INDEX_TEMPLATE = """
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
