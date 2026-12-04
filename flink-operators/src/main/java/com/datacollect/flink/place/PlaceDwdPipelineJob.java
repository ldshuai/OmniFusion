package com.datacollect.flink.place;

import com.datacollect.flink.GenericRow;
import com.datacollect.flink.io.GenericCsvArchiveSource;
import com.datacollect.flink.io.PostgresCopyUpsertSink;
import com.datacollect.flink.io.PostgresTableSource;
import com.datacollect.flink.io.SpatialFileSource;
import com.datacollect.flink.spatial.JtsSpatialFunctions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.api.common.accumulators.LongCounter;
import org.apache.flink.api.common.functions.RichFlatMapFunction;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.ProcessFunction;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 流水线 1 (ODS -> DWD)：完全由 dim_place_category_v2 与 dim_osm_tag_rule_v2 维表驱动的多源标准化与旁路质检作业。
 * 支持 GeoNames (allCountries.zip)、OSM (.osm.pbf) 及人工填报 (ods_place_manual)，
 * 输出双几何 (geom + geom_simplified) 至 dwd_place_standard，违规行旁路落入 dq_place_quarantine。
 */
public final class PlaceDwdPipelineJob {
    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4E00-\\u9FFF]");
    public static final OutputTag<GenericRow> QUARANTINE_TAG = new OutputTag<>("dwd-quarantine") {};

    private PlaceDwdPipelineJob() {}

    public static final class GeoCatRule implements Serializable {
        private static final long serialVersionUID = 1L;
        public String categoryGroup, categoryCode, categoryName, defaultStatus;
        public int displayTier;
        public double matchMaxDistM;
    }

    public static final class OsmTagRule implements Serializable {
        private static final long serialVersionUID = 1L;
        public int priority;
        public String k1, v1, k2, v2;
        public String categoryGroup, categoryCode, categoryName, defaultStatus;
        public int displayTier;
        public double matchMaxDistM;
    }

    public static void build(StreamExecutionEnvironment env, JsonNode spec) {
        String jdbcUrl = spec.path("jdbcUrl").asText();
        String dbUser = spec.path("dbUser").asText();
        String dbPass = spec.path("dbPass").asText();
        long instanceId = spec.path("instanceId").asLong(0L);
        double simplifyTol = spec.path("simplifyTolerance").asDouble(0.0008);
        long geoMaxRows = spec.path("geoMaxRows").asLong(0L);
        long osmMaxRows = spec.path("osmMaxRows").asLong(0L);

        List<DataStream<GenericRow>> validBranches = new ArrayList<>();
        List<DataStream<GenericRow>> quarantineBranches = new ArrayList<>();

        // 1. GeoNames 流
        String geoUri = spec.path("geoUri").asText("");
        if (!geoUri.isBlank()) {
            DataStream<GenericRow> geoRaw = env.fromData(1).setParallelism(1)
                    .flatMap(new GenericCsvArchiveSource(
                            "geo_src", geoUri, spec.path("geoFileName").asText("allCountries.zip"),
                            "\\t", false,
                            "geonameid,name,asciiname,alternatenames,latitude,longitude,feature_class,feature_code,country_code,cc2,admin1_code,admin2_code,admin3_code,admin4_code,population,elevation,dem,timezone,modification_date",
                            spec.path("geoZipEntry").asText("allCountries.txt"),
                            "NONE", geoMaxRows
                    )).name("geo_src:csv_input").setParallelism(1);

            SingleOutputStreamOperator<GenericRow> geoStd = geoRaw
                    .process(new GeoNamesStandardizer(jdbcUrl, dbUser, dbPass, instanceId))
                    .name("geo_std:standardize_and_gate");
            validBranches.add(geoStd);
            quarantineBranches.add(geoStd.getSideOutput(QUARANTINE_TAG));
        }

        // 2. OSM PBF 流
        String osmUri = spec.path("osmUri").asText("");
        if (!osmUri.isBlank()) {
            String osmFileName = spec.path("osmFileName").asText("china.osm.pbf");
            String defaultCountryCode = spec.path("defaultCountryCode").asText("");
            DataStream<GenericRow> osmRaw = env.fromData(1).setParallelism(1)
                    .flatMap(new SpatialFileSource(
                            "osm_src", osmUri, osmFileName,
                            "OSM_PBF", "ALL", "name,name:zh", osmMaxRows
                    )).name("osm_src:spatial_file_input").setParallelism(1);

            SingleOutputStreamOperator<GenericRow> osmStd = osmRaw
                    .process(new OsmStandardizer(jdbcUrl, dbUser, dbPass, instanceId, simplifyTol, defaultCountryCode, osmFileName))
                    .name("osm_std:standardize_simplify_gate");
            validBranches.add(osmStd);
            quarantineBranches.add(osmStd.getSideOutput(QUARANTINE_TAG));
        }

        // 3. 人工填报审核通过流 (ods_place_manual)
        if (spec.path("includeManual").asBoolean(true)) {
            DataStream<GenericRow> manualRaw = env.fromData(1).setParallelism(1)
                    .flatMap(new PostgresTableSource(
                            "manual_src", jdbcUrl, dbUser, dbPass,
                            "SELECT source_id, name_zh, primary_name, aliases::text AS aliases_json, category_group, category_code, category_name, object_status, display_tier, lon, lat, properties->>'country_code' AS country_code, properties::text AS props_json FROM ods_place_manual WHERE audit_status = 'APPROVED'",
                            1000
                    )).name("manual_src:table_input").setParallelism(1);

            DataStream<GenericRow> manualStd = manualRaw.flatMap(new RichFlatMapFunction<GenericRow, GenericRow>() {
                private transient LongCounter outCnt;
                @Override public void open(Configuration parameters) { outCnt = getRuntimeContext().getLongCounter("node.manual_std.out"); }
                @Override public void flatMap(GenericRow r, Collector<GenericRow> out) {
                    Double lon = toDouble(r.get("lon"));
                    Double lat = toDouble(r.get("lat"));
                    byte[] wkb = JtsSpatialFunctions.makePointWkb(lon, lat);
                    if (wkb == null) return;
                    String srcId = str(r.get("source_id"));
                    String nameZh = str(r.get("name_zh"));
                    String primary = str(r.get("primary_name"));
                    out.collect(new GenericRow()
                            .put("std_id", deterministicUuid("manual:" + srcId))
                            .put("source_type", "manual")
                            .put("source_id", srcId)
                            .put("name_zh", nameZh.isBlank() ? null : nameZh)
                            .put("primary_name", primary.isBlank() ? nameZh : primary)
                            .put("display_name", !nameZh.isBlank() ? nameZh : primary)
                            .put("aliases", strOr(r.get("aliases_json"), "[]"))
                            .put("category_group", str(r.get("category_group")))
                            .put("category_code", str(r.get("category_code")))
                            .put("category_name", str(r.get("category_name")))
                            .put("object_status", strOr(r.get("object_status"), "active"))
                            .put("display_tier", toInt(r.get("display_tier"), 6))
                            .put("geom_kind", "point")
                            .put("match_max_dist_m", 500.0)
                            .put("country_code", strOrNull(r.get("country_code")))
                            .put("admin1_code", null)
                            .put("admin2_code", null)
                            .put("population", null)
                            .put("elevation", null)
                            .put("raw_category", "manual")
                            .put("record_locator", "ods_place_manual:" + srcId)
                            .put("extra_attributes", strOr(r.get("props_json"), "{}"))
                            .put("geom", wkb)
                            .put("geom_simplified", wkb));
                    outCnt.add(1L);
                }
            }).name("manual_std:standardize");
            validBranches.add(manualStd);
        }

        if (!validBranches.isEmpty()) {
            DataStream<GenericRow> merged = validBranches.get(0);
            for (int i = 1; i < validBranches.size(); i++) merged = merged.union(validBranches.get(i));
            merged.addSink(new PostgresCopyUpsertSink(
                    "dwd_sink", jdbcUrl, dbUser, dbPass, "dwd_place_standard",
                    "UPSERT", "source_type,source_id", "geom,geom_simplified", "aliases,extra_attributes", 5000
            )).name("dwd_sink:table_output");
        }

        if (!quarantineBranches.isEmpty()) {
            DataStream<GenericRow> qMerged = quarantineBranches.get(0);
            for (int i = 1; i < quarantineBranches.size(); i++) qMerged = qMerged.union(quarantineBranches.get(i));
            qMerged.addSink(new PostgresCopyUpsertSink(
                    "quarantine_sink", jdbcUrl, dbUser, dbPass, "dq_place_quarantine",
                    "APPEND", "", "", "raw_payload", 2000
            )).name("quarantine_sink:table_output");
        }
    }

    private static final class GeoNamesStandardizer extends ProcessFunction<GenericRow, GenericRow> {
        private static final long serialVersionUID = 1L;
        private final String jdbcUrl, dbUser, dbPass;
        private final long instanceId;
        private transient Map<String, GeoCatRule> catMap;
        private transient ObjectMapper mapper;
        private transient LongCounter outCnt, qCnt;

        GeoNamesStandardizer(String jdbcUrl, String dbUser, String dbPass, long instanceId) {
            this.jdbcUrl = jdbcUrl; this.dbUser = dbUser; this.dbPass = dbPass; this.instanceId = instanceId;
        }

        @Override
        public void open(Configuration parameters) throws Exception {
            this.mapper = new ObjectMapper();
            this.outCnt = getRuntimeContext().getLongCounter("node.geo_std.out");
            this.qCnt = getRuntimeContext().getLongCounter("node.geo_std.quarantined");
            this.catMap = new HashMap<>();
            Class.forName("org.postgresql.Driver");
            try (Connection c = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT raw_code, category_group, category_code, category_name, default_status, display_tier, match_max_dist_m FROM dim_place_category_v2 WHERE source_scheme = 'GEONAMES'")) {
                while (rs.next()) {
                    GeoCatRule r = new GeoCatRule();
                    r.categoryGroup = rs.getString(2);
                    r.categoryCode = rs.getString(3);
                    r.categoryName = rs.getString(4);
                    r.defaultStatus = rs.getString(5);
                    r.displayTier = rs.getInt(6);
                    r.matchMaxDistM = rs.getDouble(7);
                    catMap.put(rs.getString(1), r);
                }
            }
        }

        @Override
        public void processElement(GenericRow row, Context ctx, Collector<GenericRow> out) throws Exception {
            String srcId = str(row.get("geonameid"));
            String primaryName = str(row.get("name"));
            String fc = str(row.get("feature_class"));
            String fcode = str(row.get("feature_code"));
            String rawCat = (!fc.isEmpty() && !fcode.isEmpty()) ? (fc + "." + fcode) : "";
            GeoCatRule rule = catMap.get(rawCat);
            Double lat = toDouble(row.get("latitude"));
            Double lon = toDouble(row.get("longitude"));
            byte[] wkb = JtsSpatialFunctions.makePointWkb(lon, lat);

            List<String> errs = new ArrayList<>();
            if (srcId.isEmpty() || !srcId.chars().allMatch(Character::isDigit)) errs.add("INVALID_SOURCE_ID");
            if (primaryName.isEmpty()) errs.add("MISSING_NAME");
            if (wkb == null) errs.add("INVALID_COORD");
            if (rule == null) errs.add("UNMAPPED_CATEGORY:" + rawCat);

            if (!errs.isEmpty()) {
                qCnt.add(1L);
                ctx.output(QUARANTINE_TAG, new GenericRow()
                        .put("run_instance_id", instanceId > 0 ? instanceId : null)
                        .put("source_type", "geonames")
                        .put("source_id", srcId.isEmpty() ? null : srcId)
                        .put("record_locator", str(row.get("_record_locator")))
                        .put("raw_name", primaryName)
                        .put("error_codes", String.join(",", errs))
                        .put("raw_payload", mapper.writeValueAsString(Map.of("rawCategory", rawCat, "lat", str(row.get("latitude")), "lon", str(row.get("longitude"))))));
                return;
            }

            // 优选中文名 & 去重别名
            LinkedHashSet<String> aliasSet = new LinkedHashSet<>();
            String nameZh = containsCjk(primaryName) ? primaryName : null;
            String ascii = str(row.get("asciiname"));
            if (!ascii.isEmpty() && !ascii.equals(primaryName)) aliasSet.add(ascii);
            String altRaw = str(row.get("alternatenames"));
            if (!altRaw.isEmpty()) {
                for (String a : altRaw.split(",")) {
                    String trimmed = a.trim();
                    if (trimmed.isEmpty()) continue;
                    if (nameZh == null && containsCjk(trimmed)) {
                        nameZh = trimmed;
                    }
                    if (!trimmed.equals(primaryName) && !trimmed.equals(nameZh)) {
                        aliasSet.add(trimmed);
                    }
                }
            }
            if (nameZh != null && !nameZh.equals(primaryName)) {
                aliasSet.add(primaryName);
            }
            String displayName = nameZh != null ? nameZh : primaryName;

            Long pop = toLong(row.get("population"));
            Integer elev = toIntNullable(row.get("elevation"));
            if (elev == null) elev = toIntNullable(row.get("dem"));

            out.collect(new GenericRow()
                    .put("std_id", deterministicUuid("geonames:" + srcId))
                    .put("source_type", "geonames")
                    .put("source_id", srcId)
                    .put("name_zh", nameZh)
                    .put("primary_name", primaryName)
                    .put("display_name", displayName)
                    .put("aliases", mapper.writeValueAsString(aliasSet))
                    .put("category_group", rule.categoryGroup)
                    .put("category_code", rule.categoryCode)
                    .put("category_name", rule.categoryName)
                    .put("object_status", rule.defaultStatus)
                    .put("display_tier", rule.displayTier)
                    .put("geom_kind", "point")
                    .put("match_max_dist_m", rule.matchMaxDistM)
                    .put("country_code", strOrNull(row.get("country_code")))
                    .put("admin1_code", strOrNull(row.get("admin1_code")))
                    .put("admin2_code", strOrNull(row.get("admin2_code")))
                    .put("population", pop)
                    .put("elevation", elev)
                    .put("raw_category", rawCat)
                    .put("record_locator", str(row.get("_record_locator")))
                    .put("extra_attributes", mapper.writeValueAsString(Map.of("timezone", str(row.get("timezone")), "modDate", str(row.get("modification_date")))))
                    .put("geom", wkb)
                    .put("geom_simplified", wkb));
            outCnt.add(1L);
        }
    }

    private static final class OsmStandardizer extends ProcessFunction<GenericRow, GenericRow> {
        private static final long serialVersionUID = 1L;
        private final String jdbcUrl, dbUser, dbPass;
        private final long instanceId;
        private final double simplifyTol;
        private final String defaultCountryCode;
        private final String osmFileName;
        private transient List<OsmTagRule> rules;
        private transient ObjectMapper mapper;
        private transient LongCounter outCnt, qCnt, filteredCnt;

        OsmStandardizer(String jdbcUrl, String dbUser, String dbPass, long instanceId, double simplifyTol,
                        String defaultCountryCode, String osmFileName) {
            this.jdbcUrl = jdbcUrl; this.dbUser = dbUser; this.dbPass = dbPass;
            this.instanceId = instanceId; this.simplifyTol = simplifyTol;
            this.defaultCountryCode = defaultCountryCode;
            this.osmFileName = osmFileName;
        }

        @Override
        public void open(Configuration parameters) throws Exception {
            this.mapper = new ObjectMapper();
            this.outCnt = getRuntimeContext().getLongCounter("node.osm_std.out");
            this.qCnt = getRuntimeContext().getLongCounter("node.osm_std.quarantined");
            this.filteredCnt = getRuntimeContext().getLongCounter("node.osm_std.filtered");
            this.rules = new ArrayList<>();
            Class.forName("org.postgresql.Driver");
            try (Connection c = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT priority, tag_key_1, tag_val_1, tag_key_2, tag_val_2, category_group, category_code, category_name, default_status, display_tier, match_max_dist_m FROM dim_osm_tag_rule_v2 ORDER BY priority ASC")) {
                while (rs.next()) {
                    OsmTagRule r = new OsmTagRule();
                    r.priority = rs.getInt(1);
                    r.k1 = rs.getString(2); r.v1 = rs.getString(3);
                    r.k2 = rs.getString(4); r.v2 = rs.getString(5);
                    r.categoryGroup = rs.getString(6);
                    r.categoryCode = rs.getString(7);
                    r.categoryName = rs.getString(8);
                    r.defaultStatus = rs.getString(9);
                    r.displayTier = rs.getInt(10);
                    r.matchMaxDistM = rs.getDouble(11);
                    rules.add(r);
                }
            }
        }

        @Override
        public void processElement(GenericRow row, Context ctx, Collector<GenericRow> out) throws Exception {
            String fid = str(row.get("fid"));
            String propsJson = strOr(row.get("properties_json"), "{}");
            JsonNode tags = mapper.readTree(propsJson);

            OsmTagRule matched = matchOsmRule(tags);
            if (matched == null) {
                filteredCnt.add(1L);
                return; // 不在统一地名分类范围内的普通道路/商铺跳过
            }

            String nameZh = firstNonBlank(tags, "name:zh", "name:zh-Hans", "name:zh-CN", "name:cmn");
            String primaryName = firstNonBlank(tags, "name");
            if (primaryName == null) primaryName = nameZh;
            if (nameZh == null && primaryName != null && containsCjk(primaryName)) nameZh = primaryName;

            byte[] rawWkb = row.get("geom_wkb") instanceof byte[] b ? b : JtsSpatialFunctions.hexToBytes(str(row.get("geom_wkb")));
            var fixed = JtsSpatialFunctions.validateAndFix(rawWkb, true);

            List<String> errs = new ArrayList<>();
            if (primaryName == null || primaryName.isBlank()) errs.add("MISSING_NAME");
            if (!fixed.valid()) errs.add("INVALID_GEOM");

            if (!errs.isEmpty()) {
                qCnt.add(1L);
                ctx.output(QUARANTINE_TAG, new GenericRow()
                        .put("run_instance_id", instanceId > 0 ? instanceId : null)
                        .put("source_type", "osm")
                        .put("source_id", fid)
                        .put("record_locator", fid)
                        .put("raw_name", primaryName)
                        .put("error_codes", String.join(",", errs))
                        .put("raw_payload", propsJson));
                return;
            }

            double tierTol = resolveSimplifyTolerance(matched.displayTier, simplifyTol);
            byte[] simpWkb = JtsSpatialFunctions.simplifyTopologyPreserving(fixed.wkb(), tierTol);
            LinkedHashSet<String> aliases = new LinkedHashSet<>();
            final String finalPrimary = primaryName;
            final String finalNameZh = nameZh;
            tags.fields().forEachRemaining(e -> {
                String k = e.getKey();
                if (k.startsWith("name:") || k.equals("alt_name") || k.equals("old_name") || k.equals("official_name") || k.equals("short_name")) {
                    for (String p : e.getValue().asText("").split(";")) {
                        String t = p.trim();
                        if (!t.isEmpty() && !t.equals(finalPrimary) && !t.equals(finalNameZh)) aliases.add(t);
                    }
                }
            });
            if (nameZh != null && !nameZh.equals(primaryName)) aliases.add(primaryName);
            String displayName = nameZh != null ? nameZh : primaryName;
            String status = resolveOsmStatus(tags, matched.defaultStatus);
            String rawCat = matched.k1 + "=" + matched.v1 + (matched.k2 != null ? ("+" + matched.k2 + "=" + matched.v2) : "");
            String countryCode = resolveOsmCountryCode(tags, defaultCountryCode, osmFileName);

            out.collect(new GenericRow()
                    .put("std_id", deterministicUuid("osm:" + fid))
                    .put("source_type", "osm")
                    .put("source_id", fid)
                    .put("name_zh", nameZh)
                    .put("primary_name", primaryName)
                    .put("display_name", displayName)
                    .put("aliases", mapper.writeValueAsString(aliases))
                    .put("category_group", matched.categoryGroup)
                    .put("category_code", matched.categoryCode)
                    .put("category_name", matched.categoryName)
                    .put("object_status", status)
                    .put("display_tier", matched.displayTier)
                    .put("geom_kind", fixed.geomKind())
                    .put("match_max_dist_m", matched.matchMaxDistM)
                    .put("country_code", countryCode)
                    .put("admin1_code", null)
                    .put("admin2_code", null)
                    .put("population", toLong(tags.has("population") ? tags.get("population").asText() : null))
                    .put("elevation", toIntNullable(tags.has("ele") ? tags.get("ele").asText() : null))
                    .put("raw_category", rawCat)
                    .put("record_locator", fid)
                    .put("extra_attributes", propsJson)
                    .put("geom", fixed.wkb())
                    .put("geom_simplified", simpWkb));
            outCnt.add(1L);
        }

        private OsmTagRule matchOsmRule(JsonNode tags) {
            for (OsmTagRule r : rules) {
                if (!tagMatches(tags, r.k1, r.v1)) continue;
                if (r.k2 != null && !r.k2.isBlank() && !tagMatches(tags, r.k2, r.v2)) continue;
                return r;
            }
            return null;
        }

        private static boolean tagMatches(JsonNode tags, String k, String v) {
            if (!tags.hasNonNull(k)) return false;
            if ("*".equals(v)) return !tags.get(k).asText().isBlank();
            return v.equalsIgnoreCase(tags.get(k).asText().trim());
        }

        private static String resolveOsmStatus(JsonNode tags, String defStatus) {
            if ("yes".equalsIgnoreCase(tags.path("abandoned").asText()) || "yes".equalsIgnoreCase(tags.path("disused").asText())) return "abandoned";
            if ("yes".equalsIgnoreCase(tags.path("destroyed").asText()) || "yes".equalsIgnoreCase(tags.path("demolished").asText())) return "destroyed";
            if ("yes".equalsIgnoreCase(tags.path("historic").asText())) return "historical";
            return defStatus;
        }

        private static String firstNonBlank(JsonNode tags, String... keys) {
            for (String k : keys) {
                if (tags.hasNonNull(k)) {
                    String v = tags.get(k).asText("").trim();
                    if (!v.isEmpty()) return v;
                }
            }
            return null;
        }

        private static double resolveSimplifyTolerance(int displayTier, double fallbackTol) {
            if (displayTier <= 2) return 0.005;
            if (displayTier <= 4) return 0.001;
            if (displayTier <= 6) return 0.0003;
            return fallbackTol;
        }

        private static String resolveOsmCountryCode(JsonNode tags, String defaultCountryCode, String osmFileName) {
            String fromTag = firstNonBlank(tags, "ISO3166-1:alpha2", "addr:country", "country_code");
            if (fromTag != null) {
                String norm = fromTag.toUpperCase(Locale.ROOT);
                if (norm.length() == 2 && Character.isLetter(norm.charAt(0)) && Character.isLetter(norm.charAt(1))) {
                    return norm;
                }
            }
            if (defaultCountryCode != null && !defaultCountryCode.isBlank()) {
                return defaultCountryCode.trim().toUpperCase(Locale.ROOT);
            }
            if (osmFileName != null && !osmFileName.isBlank()) {
                String lower = osmFileName.trim().toLowerCase(Locale.ROOT);
                if (lower.startsWith("taiwan")) return "TW";
                if (lower.startsWith("japan")) return "JP";
                if (lower.startsWith("us-") || lower.startsWith("usa") || lower.startsWith("united-states")) return "US";
                if (lower.startsWith("china")) return "CN";
            }
            return null;
        }
    }

    public static UUID deterministicUuid(String key) {
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean containsCjk(String s) {
        return s != null && CJK_PATTERN.matcher(s).find();
    }

    private static String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private static String strOr(Object o, String def) { String s = str(o); return s.isEmpty() ? def : s; }
    private static String strOrNull(Object o) { String s = str(o); return s.isEmpty() ? null : s; }
    private static Double toDouble(Object o) { try { return o == null ? null : Double.parseDouble(o.toString().trim()); } catch (Exception e) { return null; } }
    private static Long toLong(Object o) { try { return o == null || o.toString().isBlank() ? null : Long.parseLong(o.toString().trim()); } catch (Exception e) { return null; } }
    private static int toInt(Object o, int def) { try { return o == null ? def : Integer.parseInt(o.toString().trim()); } catch (Exception e) { return def; } }
    private static Integer toIntNullable(Object o) { try { return o == null || o.toString().isBlank() ? null : (int) Math.round(Double.parseDouble(o.toString().trim())); } catch (Exception e) { return null; } }
}
