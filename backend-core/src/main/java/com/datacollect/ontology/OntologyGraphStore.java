package com.datacollect.ontology;

import java.util.List;
import java.util.Map;

/**
 * 动态本体图谱与实例存储抽象接口。
 * 默认实现为 {@link PostgresOntologyStore}（按 ontologyId 独立数据空间隔离），
 * 后续可零侵入挂载 Ontotext GraphDB 同步实现。
 */
public interface OntologyGraphStore {
    Long upsertObject(Long ontologyId, Long objectTypeId, String pkValue, String title,
                      Map<String, Object> props, List<String> tags, String eventTimeIso, Long fileId);

    Long upsertLink(Long ontologyId, Long linkTypeId, String pkValue, Long sourceObjId, Long targetObjId,
                    Map<String, Object> props);

    List<Map<String, Object>> aggregateSharedPropertyValues(Long ontologyId, Long sharedPropertyId);
}
