package com.datacollect.etl;

import java.util.List;

public class EtlOperatorMeta {
    public record ParamField(
            String name,
            String label,
            String type,       // string / number / boolean / select / datasource / file / code
            boolean required,
            Object defaultValue,
            List<String> options,
            String placeholder
    ) {}

    public record OperatorDef(
            String operatorKey,
            String category,
            String categoryLabel,
            String name,
            int inPorts,
            int outPorts,
            String description,
            List<ParamField> paramSchema,
            List<String> supportedEngines,
            boolean supportsPreview
    ) {
        public OperatorDef(String operatorKey, String category, String categoryLabel, String name,
                           int inPorts, int outPorts, String description, List<ParamField> paramSchema) {
            this(operatorKey, category, categoryLabel, name, inPorts, outPorts, description, paramSchema, List.of(), false);
        }
    }
}
