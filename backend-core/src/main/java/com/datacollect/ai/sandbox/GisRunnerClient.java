package com.datacollect.ai.sandbox;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import java.util.*;

@Component
public class GisRunnerClient {
    private final Environment env;

    public GisRunnerClient(Environment env) { this.env = env; }

    private RestClient client() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(5000);
        return RestClient.builder().requestFactory(factory)
                .baseUrl(env.getRequiredProperty("GIS_RUNNER_URL"))
                .defaultHeader("Authorization","Bearer "+env.getRequiredProperty("GIS_RUNNER_TOKEN")).build();
    }

    public GisEvent submit(Map<String,Object> payload) {
        return client().post().uri("/jobs").body(payload).retrieve().body(GisEvent.class);
    }

    public GisEvent snapshot(UUID job) {
        return client().get().uri("/jobs/{id}",job).retrieve().body(GisEvent.class);
    }
}
