package com.datacollect.ai.sandbox;

import io.minio.*;
import io.minio.http.Method;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Internal object checks and external presigning deliberately use different endpoints. */
@Component
public class GisStorage {
    private final MinioClient internal;
    private final Environment env;

    public GisStorage(MinioClient internal, Environment env) {
        this.internal = internal;
        this.env = env;
    }

    long size(String bucket, String key) throws Exception {
        return internal.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()).size();
    }

    MinioClient signer() {
        return MinioClient.builder().endpoint(env.getRequiredProperty("OMNI_MINIO_EXTERNAL_ENDPOINT"))
                .credentials(env.getRequiredProperty("dc.minio.access-key"), env.getRequiredProperty("dc.minio.secret-key"))
                .region(env.getProperty("GIS_MINIO_REGION","us-east-1")).build();
    }

    String sign(MinioClient signer, String bucket, String key, int ttl) throws Exception {
        return signer.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder().method(Method.GET)
                .bucket(bucket).object(key).expiry(ttl).build());
    }
}
