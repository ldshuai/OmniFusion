package com.datacollect.place;

import com.datacollect.common.CryptoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S4 初始化器：注册并上架 4 个跨源融合地名标准 Open-API 服务、门户数据产品 PROD_PLACE_FUSED_V2
 * 以及 ContiNew 态势图消费应用 continew-battleground-app (APP_SIGN / QPS=200 / DailyQuota=500000)。
 */
@Component
@Order(90)
public class PlaceOpenApiSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PlaceOpenApiSeeder.class);

    public static final String APP_NAME = "continew-battleground-app";
    public static final String APP_KEY = "ak_continew_battleground_2026";
    public static final String APP_SECRET = "sk_continew_battleground_secret_2026_v2";
    public static final String PRODUCT_CODE = "PROD_PLACE_FUSED_V2";

    private final JdbcTemplate jdbc;
    private final CryptoService cryptoService;
    private final String esUser;
    private final String esPass;

    public PlaceOpenApiSeeder(
            JdbcTemplate jdbc,
            CryptoService cryptoService,
            @Value("${dc.es.username:elastic}") String esUser,
            @Value("${dc.es.password:DcElastic@2026}") String esPass) {
        this.jdbc = jdbc;
        this.cryptoService = cryptoService;
        this.esUser = esUser;
        this.esPass = esPass;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            long pgDsId = ensurePgDatasource();
            long esDsId = ensureEsDatasource();
            long esResId = ensureResource("跨源融合地名ES检索索引（版本指针）", esDsId, "@ACTIVE_PLACE_ES_INDEX",
                    "绑定 dws_place_publication_state.active_es_index 动态版本指针，保证 ES 与 PostGIS 严格同版");
            long pgResId = ensureResource("跨源融合地名PostGIS发布视图", pgDsId, "v_dws_place_fused",
                    "蓝绿原子切流视图，包含 1440 万+ 全球与中国跨源融合地名及双几何列 (geom / geom_simplified)");
            long catResId = ensureResource("跨源融合地名统一分类维表", pgDsId, "dim_place_category_v2",
                    "GeoNames 与 OSM 共用的两级统一地名分类字典及双源映射规则");

            List<Long> serviceIds = new ArrayList<>();
            serviceIds.add(upsertService(
                    "place-search",
                    "地名全文/外文/拼音多音字检索API",
                    "地理地名服务",
                    esResId,
                    "ES_TEMPLATE",
                    PLACE_SEARCH_DSL,
                    PLACE_SEARCH_PARAMS,
                    "[\"id\",\"displayName\",\"primaryName\",\"aliases\",\"categoryGroup\",\"categoryName\",\"objectStatus\",\"sourceMode\",\"isFused\",\"geomKind\",\"displayTier\",\"bboxMinLon\",\"bboxMinLat\",\"bboxMaxLon\",\"bboxMaxLat\"]",
                    30, 100, 200,
                    "基于 Elasticsearch analysis-ik + analysis-pinyin，支持中文、外文别名、全拼、简拼及多音字毫秒级检索并返回 bbox"
            ));

            serviceIds.add(upsertService(
                    "place-page",
                    "融合地名多维筛选分页查询API",
                    "地理地名服务",
                    esResId,
                    "ES_TEMPLATE",
                    PLACE_PAGE_DSL,
                    PLACE_PAGE_PARAMS,
                    "[\"id\",\"displayName\",\"primaryName\",\"aliases\",\"categoryGroup\",\"categoryCode\",\"categoryName\",\"objectStatus\",\"sourceMode\",\"isFused\",\"geomKind\",\"displayTier\",\"countryCode\",\"bboxMinLon\",\"bboxMinLat\",\"bboxMaxLon\",\"bboxMaxLat\"]",
                    10, 100, 200,
                    "面向 1440 万+ 融合地名的多条件组合筛选与分页查询（支持关键词/来源模式/分类大类与细类/国家代码/状态/几何类型）"
            ));

            serviceIds.add(upsertService(
                    "place-categories",
                    "地名统一分类体系与双源映射规则API",
                    "地理地名服务",
                    catResId,
                    "SQL",
                    PLACE_CATEGORIES_SQL,
                    PLACE_CATEGORIES_PARAMS,
                    "[\"categoryGroup\",\"categoryCode\",\"categoryName\",\"displayTier\",\"defaultStatus\",\"matchMaxDistM\",\"geonamesRuleCount\",\"osmRuleCount\",\"geonamesRules\",\"osmRules\"]",
                    300, 1000, 200,
                    "查询地名统一分类大类与细类全集，以及各细类关联的 GeoNames 细码与 OSM 标签映射规则"
            ));

            serviceIds.add(upsertService(
                    "place-viewport",
                    "地名地图视窗零漏检空间查询API",
                    "地理地名服务",
                    pgResId,
                    "SQL",
                    PLACE_VIEWPORT_SQL,
                    PLACE_VIEWPORT_PARAMS,
                    "[\"id\",\"displayName\",\"categoryGroup\",\"categoryName\",\"sourceMode\",\"isFused\",\"geomKind\",\"displayTier\",\"geometryJson\"]",
                    300, 5000, 200,
                    "基于六分区 Partial GiST(geom_simplified) 与 GeoHash 物理聚簇热表零漏检查询抽稀轮廓"
            ));

            serviceIds.add(upsertService(
                    "place-geometry",
                    "地名全精度原生几何按需查询API",
                    "地理地名服务",
                    pgResId,
                    "SQL",
                    PLACE_GEOMETRY_SQL,
                    PLACE_ID_PARAM,
                    "[\"id\",\"geomKind\",\"bboxMinLon\",\"bboxMinLat\",\"bboxMaxLon\",\"bboxMaxLat\",\"geometryJson\"]",
                    60, 10, 200,
                    "按 ID 懒加载全精度原生 geom GeoJSON 及外包框，用于地图高亮与精准定位"
            ));

            serviceIds.add(upsertService(
                    "place-detail",
                    "地名融合详情与双源证据溯源API",
                    "地理地名服务",
                    pgResId,
                    "SQL",
                    PLACE_DETAIL_SQL,
                    PLACE_ID_PARAM,
                    "[\"id\",\"displayName\",\"nameZh\",\"primaryName\",\"aliases\",\"categoryGroup\",\"categoryCode\",\"categoryName\",\"objectStatus\",\"displayTier\",\"sourceMode\",\"isFused\",\"geomKind\",\"countryCode\",\"admin1Code\",\"admin2Code\",\"population\",\"elevation\",\"bboxMinLon\",\"bboxMinLat\",\"bboxMaxLon\",\"bboxMaxLat\",\"linkedSources\",\"osmRawCategory\",\"osmExtraAttributes\",\"geonamesRawCategory\",\"geonamesRecordLocator\",\"geonamesExtraAttributes\"]",
                    30, 10, 200,
                    "查询融合地名完整元数据、多语别名及关联的 OSM / GeoNames 双源原始证据与匹配得分"
            ));

            ensurePortalProduct(serviceIds);
            ensureConsumerAppAndGrants(serviceIds);
            log.info("S4 Place Open-API services ({}), portal product {}, and consumer app {} ready.", serviceIds.size(), PRODUCT_CODE, APP_NAME);
        } catch (Exception e) {
            log.warn("S4 PlaceOpenApiSeeder warning: {}", e.getMessage());
        }
    }

    private long ensurePgDatasource() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM ds_datasource WHERE ds_type = 'POSTGRESQL' ORDER BY id ASC LIMIT 1", Long.class);
        return ids.isEmpty() ? 1L : ids.get(0);
    }

    private long ensureEsDatasource() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM ds_datasource WHERE UPPER(ds_type) IN ('ES', 'ELASTICSEARCH') ORDER BY id ASC LIMIT 1", Long.class);
        String encPass = cryptoService.encryptSm4(esPass);
        if (!ids.isEmpty()) {
            long id = ids.get(0);
            jdbc.update("UPDATE ds_datasource SET host = 'elasticsearch', port = 9200, username = ?, password_enc = ?, status = 1 WHERE id = ?",
                    esUser, encPass, id);
            return id;
        }
        return jdbc.queryForObject(
                "INSERT INTO ds_datasource (name, ds_type, host, port, username, password_enc, status, created_by) VALUES ('dc-elasticsearch', 'ES', 'elasticsearch', 9200, ?, ?, 1, 1) RETURNING id",
                Long.class, esUser, encPass);
    }

    private long ensureResource(String name, long dsId, String tableName, String desc) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM data_resource WHERE table_name = ? AND datasource_id = ? LIMIT 1", Long.class, tableName, dsId);
        if (!ids.isEmpty()) {
            return ids.get(0);
        }
        return jdbc.queryForObject(
                "INSERT INTO data_resource (name, resource_type, datasource_id, table_name, description, created_by) VALUES (?, 'DB_TABLE', ?, ?, ?, 1) RETURNING id",
                Long.class, name, dsId, tableName, desc);
    }

    private long upsertService(
            String serviceCode, String name, String category, long resourceId,
            String apiMode, String sqlTemplate, String reqParamsJson, String respFieldsJson,
            int cacheTtlSec, int maxPageSize, int qpsLimit, String description) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM data_service_api WHERE service_code = ?", Long.class, serviceCode);
        if (!ids.isEmpty()) {
            long id = ids.get(0);
            jdbc.update("""
                    UPDATE data_service_api
                       SET name = ?, category = ?, resource_id = ?, api_mode = ?, sql_template = ?,
                           req_params_json = CAST(? AS JSONB), resp_fields_json = CAST(? AS JSONB),
                           auth_mode = 'APP_SIGN', status = 'PUBLISHED', enabled = TRUE,
                           cache_ttl_sec = ?, max_page_size = ?, qps_limit = ?, description = ?, updated_at = NOW()
                     WHERE id = ?
                    """, name, category, resourceId, apiMode, sqlTemplate, reqParamsJson, respFieldsJson,
                    cacheTtlSec, maxPageSize, qpsLimit, description, id);
            return id;
        }
        return jdbc.queryForObject("""
                INSERT INTO data_service_api (
                    service_code, name, category, resource_id, http_method,
                    req_params_json, resp_fields_json, api_mode, sql_template,
                    auth_mode, status, enabled, cache_ttl_sec, max_page_size, qps_limit, description, created_by
                ) VALUES (
                    ?, ?, ?, ?, 'GET',
                    CAST(? AS JSONB), CAST(? AS JSONB), ?, ?,
                    'APP_SIGN', 'PUBLISHED', TRUE, ?, ?, ?, ?, 1
                ) RETURNING id
                """, Long.class,
                serviceCode, name, category, resourceId,
                reqParamsJson, respFieldsJson, apiMode, sqlTemplate,
                cacheTtlSec, maxPageSize, qpsLimit, description);
    }

    private void ensurePortalProduct(List<Long> serviceIds) {
        String svcIdsJson = serviceIds.toString();
        List<Long> ids = jdbc.queryForList("SELECT id FROM data_product WHERE product_code = ?", Long.class, PRODUCT_CODE);
        if (!ids.isEmpty()) {
            jdbc.update("UPDATE data_product SET service_ids = CAST(? AS JSONB), published = TRUE, status = 'PUBLISHED', updated_at = NOW() WHERE id = ?",
                    svcIdsJson, ids.get(0));
            return;
        }
        jdbc.update("""
                INSERT INTO data_product (
                    product_code, name, description, delivery_type, service_ids,
                    delivery_cfg, tag_ids, published, access_policy, status, owner_id, sla_desc, created_by
                ) VALUES (
                    ?, '全球与中国跨源融合地名标准服务',
                    '汇聚全球 GeoNames 与中国 OSM 跨源空间互补融合地名（1440 万+），提供全文/拼音多音字检索、零漏检视窗查询、全精度原生几何懒加载与双源证据溯源 4 项标准 Open-API 服务。',
                    'API', CAST(? AS JSONB), '{}'::jsonb, '[]'::jsonb, TRUE, 'PUBLIC', 'PUBLISHED', 1, '蓝绿零停机切流 / <50ms 检索响应', 1
                )
                """, PRODUCT_CODE, svcIdsJson);
    }

    private void ensureConsumerAppAndGrants(List<Long> serviceIds) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM data_service_app WHERE name = ? OR app_key = ? LIMIT 1", Long.class, APP_NAME, APP_KEY);
        long appId;
        if (!ids.isEmpty()) {
            appId = ids.get(0);
            jdbc.update("UPDATE data_service_app SET app_key = ?, app_secret_enc = ?, default_qps_limit = 200, default_daily_quota = 500000, status = 'ACTIVE', updated_at = NOW() WHERE id = ?",
                    APP_KEY, cryptoService.encryptSm4(APP_SECRET), appId);
        } else {
            appId = jdbc.queryForObject("""
                    INSERT INTO data_service_app (
                        name, app_key, app_secret_enc, owner_user_id, description,
                        default_qps_limit, default_daily_quota, status
                    ) VALUES (?, ?, ?, 1, 'ContiNew /battleGround 态势图无状态薄代理消费应用 (HMAC-SHA256 签名鉴权)', 200, 500000, 'ACTIVE')
                    RETURNING id
                    """, Long.class, APP_NAME, APP_KEY, cryptoService.encryptSm4(APP_SECRET));
        }

        for (Long svcId : serviceIds) {
            jdbc.update("""
                    INSERT INTO data_app_api_grant (app_id, service_id, qps_limit, daily_quota, enabled)
                    VALUES (?, ?, 200, 500000, TRUE)
                    ON CONFLICT (app_id, service_id) DO UPDATE SET qps_limit = 200, daily_quota = 500000, enabled = TRUE
                    """, appId, svcId);
        }
    }

    private static final String PLACE_SEARCH_PARAMS = """
            [
              {"name": "q", "label": "关键词/外文/拼音", "dataType": "STRING", "required": true},
              {"name": "sourceMode", "label": "来源模式(all/fused/geonames/osm/manual)", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "categoryGroup", "label": "13大类编码", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "objectStatus", "label": "对象状态", "dataType": "STRING", "required": false, "defaultVal": "active"}
            ]
            """;

    private static final String PLACE_SEARCH_DSL = """
            {
              "from": #{from},
              "size": #{size},
              "track_total_hits": 10000,
              "query": {
                "function_score": {
                  "query": {
                    "bool": {
                      "filter": [
                        {"term": {"objectStatus": "#{objectStatus}"}}
                        /*[ , {"terms": {"sourceMode": #{sourceModesJson}}} ]*/
                        /*[ , {"term": {"categoryGroup": "#{categoryGroup}"}} ]*/
                      ],
                      "should": [
                        {"term": {"displayName.keyword": {"value": "#{qLower}", "boost": 100}}},
                        {"term": {"aliases.keyword": {"value": "#{qLower}", "boost": 70}}},
                        {"match": {"displayName": {"query": "#{q}", "boost": 40}}},
                        {"match_phrase": {"primaryName": {"query": "#{q}", "boost": 35}}},
                        {"match": {"displayName.pinyin": {"query": "#{q}", "boost": 25}}},
                        {"match": {"aliases.pinyin": {"query": "#{q}", "boost": 15}}},
                        {"match": {"displayName.contains": {"query": "#{q}", "boost": 8}}}
                      ],
                      "minimum_should_match": 1
                    }
                  },
                  "functions": [
                    {"filter": {"term": {"displayTier": 1}}, "weight": 2.4},
                    {"filter": {"term": {"displayTier": 2}}, "weight": 2.0},
                    {"filter": {"term": {"displayTier": 3}}, "weight": 1.6},
                    {"filter": {"term": {"displayTier": 4}}, "weight": 1.3},
                    {"filter": {"term": {"isFused": true}}, "weight": 1.25}
                  ],
                  "score_mode": "multiply",
                  "boost_mode": "multiply"
                }
              }
            }
            """;

    private static final String PLACE_VIEWPORT_PARAMS = """
            [
              {"name": "west", "label": "西经", "dataType": "DOUBLE", "required": true},
              {"name": "south", "label": "南纬", "dataType": "DOUBLE", "required": true},
              {"name": "east", "label": "东经", "dataType": "DOUBLE", "required": true},
              {"name": "north", "label": "北纬", "dataType": "DOUBLE", "required": true},
              {"name": "displayTier", "label": "展示档位(1-6)", "dataType": "INTEGER", "required": true},
              {"name": "sourceMode", "label": "来源模式", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "categoryGroup", "label": "13大类编码", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "objectStatus", "label": "对象状态", "dataType": "STRING", "required": false, "defaultVal": "active"}
            ]
            """;

    private static final String PLACE_VIEWPORT_SQL = """
            WITH env AS (
                SELECT ST_MakeEnvelope(#{west}, #{south}, #{east}, #{north}, 4326) AS box
            )
            SELECT
                v.id::text AS id,
                v.display_name AS "displayName",
                c.category_group AS "categoryGroup",
                c.category_name AS "categoryName",
                CASE v.source_mode WHEN 1 THEN 'fused' WHEN 2 THEN 'geonames' WHEN 3 THEN 'osm' ELSE 'manual' END AS "sourceMode",
                v.is_fused AS "isFused",
                CASE v.geom_kind WHEN 1 THEN 'point' WHEN 2 THEN 'line' ELSE 'area' END AS "geomKind",
                v.display_tier AS "displayTier",
                ST_AsGeoJSON(v.geom_simplified, 5) AS "geometryJson"
            FROM v_dws_place_viewport v
            CROSS JOIN env
            JOIN dim_place_category_dict c ON c.category_id = v.category_id
            WHERE v.object_status = CASE #{objectStatus}
                      WHEN 'active' THEN 1
                      WHEN 'historical' THEN 2
                      WHEN 'abandoned' THEN 3
                      WHEN 'destroyed' THEN 4
                      ELSE 1
                  END
              AND v.display_tier <= #{displayTier}
              AND ST_Intersects(v.geom_simplified, env.box)
              /*[ AND (
                    #{sourceMode} = 'all'
                 OR (#{sourceMode} = 'fused' AND v.is_fused = TRUE)
                 OR (#{sourceMode} = 'geonames' AND v.source_mode IN (1, 2))
                 OR (#{sourceMode} = 'osm' AND v.source_mode IN (1, 3))
                 OR (#{sourceMode} = 'manual' AND v.source_mode = 4)
              ) ]*/
              /*[ AND c.category_group = #{categoryGroup} ]*/
            ORDER BY v.display_tier ASC, v.is_fused DESC, v.population DESC NULLS LAST, v.id ASC
            """;

    private static final String PLACE_ID_PARAM = """
            [
              {"name": "id", "label": "融合地名UUID", "dataType": "STRING", "required": true}
            ]
            """;

    private static final String PLACE_GEOMETRY_SQL = """
            SELECT
                id::text AS id,
                CASE geom_kind WHEN 1 THEN 'point' WHEN 2 THEN 'line' ELSE 'area' END AS "geomKind",
                bbox_min_lon AS "bboxMinLon",
                bbox_min_lat AS "bboxMinLat",
                bbox_max_lon AS "bboxMaxLon",
                bbox_max_lat AS "bboxMaxLat",
                ST_AsGeoJSON(geom_full, 7) AS "geometryJson"
            FROM v_dws_place_detail
            WHERE id = CAST(#{id} AS UUID)
            """;

    private static final String PLACE_DETAIL_SQL = """
            SELECT
                f.id::text AS id,
                f.display_name AS "displayName",
                f.name_zh AS "nameZh",
                f.primary_name AS "primaryName",
                f.aliases::text AS aliases,
                c.category_group AS "categoryGroup",
                f.category_code AS "categoryCode",
                c.category_name AS "categoryName",
                CASE f.object_status WHEN 1 THEN 'active' WHEN 2 THEN 'historical' WHEN 3 THEN 'abandoned' WHEN 4 THEN 'destroyed' ELSE 'active' END AS "objectStatus",
                f.display_tier AS "displayTier",
                CASE f.source_mode WHEN 1 THEN 'fused' WHEN 2 THEN 'geonames' WHEN 3 THEN 'osm' ELSE 'manual' END AS "sourceMode",
                f.is_fused AS "isFused",
                CASE f.geom_kind WHEN 1 THEN 'point' WHEN 2 THEN 'line' ELSE 'area' END AS "geomKind",
                f.country_code AS "countryCode",
                f.admin1_code AS "admin1Code",
                f.admin2_code AS "admin2Code",
                f.population AS population,
                f.elevation AS elevation,
                f.bbox_min_lon AS "bboxMinLon",
                f.bbox_min_lat AS "bboxMinLat",
                f.bbox_max_lon AS "bboxMaxLon",
                f.bbox_max_lat AS "bboxMaxLat",
                f.linked_sources::text AS "linkedSources",
                o.raw_category AS "osmRawCategory",
                o.extra_attributes::text AS "osmExtraAttributes",
                g.raw_category AS "geonamesRawCategory",
                g.record_locator AS "geonamesRecordLocator",
                g.extra_attributes::text AS "geonamesExtraAttributes"
            FROM v_dws_place_detail f
            JOIN dim_place_category_dict c ON c.category_id = f.category_id
            LEFT JOIN dwd_place_standard o
              ON o.std_id = NULLIF(f.linked_sources->'osm'->>'stdId', '')::uuid
            LEFT JOIN dwd_place_standard g
              ON g.std_id = NULLIF(f.linked_sources->'geonames'->>'stdId', '')::uuid
            WHERE f.id = CAST(#{id} AS UUID)
            """;

    private static final String PLACE_PAGE_PARAMS = """
            [
              {"name": "q", "label": "关键词/外文/拼音", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "sourceMode", "label": "来源模式(all/fused/geonames/osm/manual)", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "categoryGroup", "label": "分类大类编码", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "categoryCode", "label": "分类细类编码", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "countryCode", "label": "国家/地区代码(ISO-2)", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "objectStatus", "label": "对象状态", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "geomKind", "label": "几何类型(point/line/area)", "dataType": "STRING", "required": false, "defaultVal": ""},
              {"name": "displayTier", "label": "展示层级(1-6)", "dataType": "STRING", "required": false, "defaultVal": ""}
            ]
            """;

    private static final String PLACE_PAGE_DSL = """
            {
              "from": #{from},
              "size": #{size},
              "track_total_hits": true,
              "query": {
                "function_score": {
                  "query": {
                    "bool": {
                      "filter": [
                        {"match_all": {}}
                        /*[ , {"term": {"objectStatus": "#{objectStatus}"}} ]*/
                        /*[ , {"terms": {"sourceMode": #{sourceModesJson}}} ]*/
                        /*[ , {"term": {"categoryGroup": "#{categoryGroup}"}} ]*/
                        /*[ , {"term": {"categoryCode": "#{categoryCode}"}} ]*/
                        /*[ , {"term": {"countryCode": "#{countryCode}"}} ]*/
                        /*[ , {"term": {"geomKind": "#{geomKind}"}} ]*/
                        /*[ , {"term": {"displayTier": "#{displayTier}"}} ]*/
                      ]
                      /*[ , "should": [
                        {"term": {"displayName.keyword": {"value": "#{qLower}", "boost": 100}}},
                        {"term": {"aliases.keyword": {"value": "#{qLower}", "boost": 70}}},
                        {"match": {"displayName": {"query": "#{q}", "boost": 40}}},
                        {"match_phrase": {"primaryName": {"query": "#{q}", "boost": 35}}},
                        {"match": {"displayName.pinyin": {"query": "#{q}", "boost": 25}}},
                        {"match": {"aliases.pinyin": {"query": "#{q}", "boost": 15}}},
                        {"match": {"displayName.contains": {"query": "#{q}", "boost": 8}}}
                      ], "minimum_should_match": 1 ]*/
                    }
                  },
                  "functions": [
                    {"filter": {"term": {"displayTier": 1}}, "weight": 2.4},
                    {"filter": {"term": {"displayTier": 2}}, "weight": 2.0},
                    {"filter": {"term": {"displayTier": 3}}, "weight": 1.6},
                    {"filter": {"term": {"displayTier": 4}}, "weight": 1.3},
                    {"filter": {"term": {"isFused": true}}, "weight": 1.25}
                  ],
                  "score_mode": "multiply",
                  "boost_mode": "multiply"
                }
              },
              "sort": [
                {"_score": "desc"},
                {"displayTier": "asc"},
                {"isFused": "desc"}
              ]
            }
            """;

    private static final String PLACE_CATEGORIES_PARAMS = """
            [
              {"name": "categoryGroup", "label": "分类大类编码", "dataType": "STRING", "required": false, "defaultVal": ""}
            ]
            """;

    private static final String PLACE_CATEGORIES_SQL = """
            SELECT
                COALESCE(gn.category_group, osm.category_group) AS "categoryGroup",
                COALESCE(gn.category_code, osm.category_code) AS "categoryCode",
                COALESCE(gn.category_name, osm.category_name) AS "categoryName",
                LEAST(COALESCE(gn.display_tier, 6), COALESCE(osm.display_tier, 6)) AS "displayTier",
                COALESCE(gn.default_status, osm.default_status, 'active') AS "defaultStatus",
                GREATEST(COALESCE(gn.match_max_dist_m, 0), COALESCE(osm.match_max_dist_m, 0)) AS "matchMaxDistM",
                COALESCE(gn.gn_rule_count, 0) AS "geonamesRuleCount",
                COALESCE(osm.osm_rule_count, 0) AS "osmRuleCount",
                COALESCE(gn.gn_rules, '[]'::jsonb)::text AS "geonamesRules",
                COALESCE(osm.osm_rules, '[]'::jsonb)::text AS "osmRules"
            FROM (
                SELECT category_group, category_code, category_name,
                       MIN(display_tier) AS display_tier,
                       MIN(default_status) AS default_status,
                       MAX(match_max_dist_m) AS match_max_dist_m,
                       COUNT(*) AS gn_rule_count,
                       jsonb_agg(jsonb_build_object(
                           'source', source_scheme,
                           'code', raw_code,
                           'defaultStatus', default_status,
                           'displayTier', display_tier,
                           'matchMaxDistM', match_max_dist_m,
                           'extraRole', extra_role
                       ) ORDER BY raw_code) AS gn_rules
                FROM dim_place_category_v2
                GROUP BY category_group, category_code, category_name
            ) gn
            FULL OUTER JOIN (
                SELECT category_group, category_code, category_name,
                       MIN(display_tier) AS display_tier,
                       MIN(default_status) AS default_status,
                       MAX(match_max_dist_m) AS match_max_dist_m,
                       COUNT(*) AS osm_rule_count,
                       jsonb_agg(jsonb_build_object(
                           'source', 'OSM',
                           'priority', priority,
                           'tag', tag_key_1 || '=' || tag_val_1 ||
                                  CASE WHEN tag_key_2 IS NOT NULL AND tag_key_2 <> ''
                                       THEN ' & ' || tag_key_2 || '=' || COALESCE(tag_val_2, '*')
                                       ELSE '' END,
                           'defaultStatus', default_status,
                           'displayTier', display_tier,
                           'matchMaxDistM', match_max_dist_m
                       ) ORDER BY priority) AS osm_rules
                FROM dim_osm_tag_rule_v2
                GROUP BY category_group, category_code, category_name
            ) osm
              ON gn.category_group = osm.category_group
             AND gn.category_code = osm.category_code
            WHERE 1 = 1
              /*[ AND COALESCE(gn.category_group, osm.category_group) = #{categoryGroup} ]*/
            ORDER BY 1 ASC, 4 ASC, 2 ASC
            """;
}
