package com.datacollect.ai.sandbox;

import java.util.*;

/** Publishes verified outputs and binds their stable references to the calling run. */
public interface GisPublisher {
    Map<String,Object> publish(UUID job, UUID run, List<String> paths);
}
