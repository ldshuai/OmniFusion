package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.nio.file.*;
import java.util.*;

@Service
public class GisArtifacts implements GisPublisher {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MinioClient minio;
    private final ObjectMapper json;
    private final Environment env;
    private final GisAccess access;

    public GisArtifacts(JdbcTemplate db, TransactionTemplate tx, MinioClient minio, ObjectMapper json,
                        Environment env, GisAccess access) {
        this.db=db;
        this.tx=tx;
        this.minio=minio;
        this.json=json;
        this.env=env;
        this.access=access;
    }

    private Map<String,Object> authorized(UUID job, UUID run, boolean lock) {
        var rows=db.queryForList("""
                SELECT j.* FROM ai_gis_job j JOIN ai_conversation c ON c.id=j.conversation_id
                JOIN ai_run r ON r.conversation_id=c.id
                WHERE j.job_id=? AND r.id=? AND r.state='running' AND j.execution_state='succeeded'
                AND j.delivery_state NOT IN ('waiting','pending_resume','suppressed')
                AND (r.client_message_id NOT LIKE 'gis-completed:%' OR j.resume_run_id=r.id)
                AND c.owner_id=j.owner_id AND c.deleted_at IS NULL AND c.thread_id=j.thread_id
                AND c.agent IN ('data-governance','data-governance-private')
                """+(lock?" FOR UPDATE OF r,j,c":""),job,run);
        if (rows.size()!=1) throw new BusinessException(409,"当前运行不可发布该成果");
        var row=rows.get(0);
        access.actor((long)row.get("owner_id"));
        return row;
    }

    private record Upload(String path, String name, String mime, String bucket, String key, long size, String hash) {}

    @Override public Map<String,Object> publish(UUID job, UUID run, List<String> paths) {
        var row=authorized(job,run,false);
        try {
            var outputs=json.treeToValue(json.readTree(row.get("snapshot").toString()).get("outputs"),GisEvent.Output[].class);
            var bundles=GisOutputFiles.select(job,List.of(outputs),paths);
            var existing=db.queryForList("SELECT relative_path FROM ai_gis_artifact WHERE job_id=?",String.class,job);
            var uploads=new ArrayList<Upload>();
            for (var bundle:bundles) {
                if (existing.contains(bundle.path())) continue;
                Path root=GisOutputFiles.directory(Path.of(env.getRequiredProperty("OMNI_DEERFLOW_HOME")),
                        access.userId(),(String)row.get("thread_id"),job);
                uploads.add(upload(job,root,bundle));
            }
            var probe=bundles.size()==1 ? readProbe(job,uploads) : Map.of();
            return tx.execute(status->{
                authorized(job,run,true);
                for (Upload u:uploads) {
                    db.update("""
                        INSERT INTO ai_gis_artifact(artifact_id,job_id,relative_path,file_name,mime_type,bucket,object_key,size_bytes,sha256)
                        VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(job_id,relative_path) DO NOTHING
                        """,UUID.randomUUID(),job,u.path,u.name,u.mime,u.bucket,u.key,u.size,u.hash);
                }
                if (db.queryForObject("SELECT sum(size_bytes) FROM ai_gis_artifact WHERE job_id=?",Long.class,job)
                        > SandboxStagingService.BYTES) throw GisOutputFiles.invalid();
                var result=new ArrayList<Map<String,Object>>();
                for (var bundle:bundles) {
                    var item=db.queryForMap("SELECT "+FIELDS+" FROM ai_gis_artifact a WHERE job_id=? AND relative_path=?",job,bundle.path());
                    db.update("INSERT INTO ai_gis_publication VALUES(?,?) ON CONFLICT DO NOTHING",run,item.get("artifactId"));
                    result.add(item);
                }
                if (!probe.isEmpty()) return Map.<String,Object>of("artifacts",result,"probe",probe);
                return Map.<String,Object>of("artifacts",result);
            });
        } catch (BusinessException e) { throw e; }
        catch (Exception error) { throw new BusinessException(503,"成果发布中断，请仅重试发布，勿重算"); }
    }

    // Report-only discovery must be useful even though the Runner never forwards stdout.
    // Never forward arbitrary report text, paths, WKT, URLs or connection parameters.
    private Map<String,Object> readProbe(UUID job,List<Upload> uploads) throws Exception {
        String bucket,key;
        if (uploads.isEmpty()) {
            var ref=db.queryForMap("SELECT bucket,object_key FROM ai_gis_artifact WHERE job_id=? AND relative_path='report.json'",job);
            bucket=(String)ref.get("bucket");
            key=(String)ref.get("object_key");
        } else {
            bucket=uploads.get(0).bucket();
            key=uploads.get(0).key();
        }
        try (var stream=minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            return safeProbe(json.readTree(stream).path("probe"));
        }
    }

    static Map<String,Object> safeProbe(com.fasterxml.jackson.databind.JsonNode probe) {
        var result=new LinkedHashMap<String,Object>();
        if (probe.path("crsKnown").isBoolean()) result.put("crsKnown",probe.get("crsKnown").booleanValue());
        for (String field:List.of("sourceEpsg","featureCount","bandCount","width","height")) {
            var value=probe.path(field);
            if (field.equals("sourceEpsg") && !Boolean.TRUE.equals(result.get("crsKnown"))) continue;
            if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>=0)
                result.put(field,value.longValue());
        }
        return result;
    }

    private Upload upload(UUID job, Path root, GisOutputFiles.Bundle bundle) throws Exception {
        String bucket=env.getProperty("dc.minio.default-bucket","datacollect-files");
        Path temp=Files.createTempFile("gis-publish-", ".tmp");
        try {
            String hash=GisOutputFiles.freeze(root,bundle,temp,json);
            long size=Files.size(temp);
            if (size>SandboxStagingService.BYTES) throw GisOutputFiles.invalid();
            String key="gis-results/"+job+"/"+UUID.nameUUIDFromBytes(bundle.path().getBytes(java.nio.charset.StandardCharsets.UTF_8))+"/"+hash;
            // A prior upload may have committed before the metadata transaction was interrupted.
            try {
                var stat=minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
                if (stat.size()!=size || !hash.equals(stat.userMetadata().get("sha256"))) throw GisOutputFiles.invalid();
            } catch (ErrorResponseException missing) {
                if (!"NoSuchKey".equals(missing.errorResponse().code())) throw missing;
                try (var in=Files.newInputStream(temp)) {
                    minio.putObject(PutObjectArgs.builder().bucket(bucket).object(key).contentType(bundle.mime())
                            .userMetadata(Map.of("sha256",hash)).stream(in,size,-1).build());
                }
            }
            return new Upload(bundle.path(),bundle.name(),bundle.mime(),bucket,key,size,hash);
        } finally { Files.deleteIfExists(temp); }
    }

    private static final String FIELDS="""
        'gis' AS kind,a.artifact_id AS "artifactId",a.job_id AS "jobId",a.file_name AS name,
        a.mime_type AS "mimeType",a.size_bytes AS "sizeBytes"
        """;

    public static List<Map<String,Object>> forJob(JdbcTemplate db, UUID job) {
        return db.queryForList("SELECT "+FIELDS+" FROM ai_gis_artifact a WHERE job_id=? ORDER BY file_name",job);
    }

    public static List<Map<String,Object>> forRun(JdbcTemplate db, UUID run) {
        return db.queryForList("SELECT DISTINCT "+FIELDS+"""
            FROM ai_gis_artifact a JOIN ai_gis_publication p USING(artifact_id)
            JOIN ai_gis_job j ON j.job_id=a.job_id
            WHERE p.run_id=? OR (j.resume_run_id=? AND p.run_id=j.origin_run_id AND j.message_id IS NULL)
            ORDER BY name,"artifactId"
            """,run,run);
    }

    public ResponseEntity<StreamingResponseBody> download(long owner, UUID conversation, UUID artifact) {
        access.actor(owner);
        var rows=db.queryForList("""
            SELECT a.* FROM ai_gis_artifact a JOIN ai_gis_job j ON j.job_id=a.job_id
            JOIN ai_conversation c ON c.id=j.conversation_id
            WHERE a.artifact_id=? AND c.id=? AND c.owner_id=? AND j.owner_id=c.owner_id AND c.deleted_at IS NULL
            AND c.thread_id=j.thread_id AND j.execution_state='succeeded' AND j.delivery_state<>'suppressed'
            AND c.agent IN ('data-governance','data-governance-private')
            """,artifact,conversation,owner);
        if (rows.size()!=1) throw new BusinessException(404,"成果不存在或无权下载");
        var row=rows.get(0);
        StreamingResponseBody stream=out->{
            try (var in=minio.getObject(GetObjectArgs.builder().bucket((String)row.get("bucket"))
                    .object((String)row.get("object_key")).build())) { in.transferTo(out); }
            catch (Exception e) { throw new java.io.IOException("成果读取中断"); }
        };
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
                        .filename((String)row.get("file_name"),java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .contentLength((long)row.get("size_bytes")).contentType(MediaType.parseMediaType((String)row.get("mime_type")))
                .body(stream);
    }
}
