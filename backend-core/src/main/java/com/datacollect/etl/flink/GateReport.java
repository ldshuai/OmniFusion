package com.datacollect.etl.flink;

import com.datacollect.etl.DagModels.DagNode;
import java.util.*;

/** 普通作业与分阶段作业共用的门禁对账。 */
public record GateReport(String summary, String error, boolean warning) {
    public static GateReport read(DagNode node, Map<String,Long> acc) {
        var p = node.safeParams();
        String prefix = "node." + node.id();
        long in = acc.getOrDefault(prefix + ".in",0L);
        long out = acc.getOrDefault(prefix + ".out",0L);
        long bad = acc.getOrDefault(prefix + ".quarantined",0L);
        long written = acc.getOrDefault(prefix + "_quarantine.out",0L);
        boolean failed = acc.getOrDefault(prefix + ".failed",0L) != 0;
        String action = Objects.toString(p.get("failAction"),"BLOCK").toUpperCase(Locale.ROOT);
        boolean warn = failed && "WARN".equals(action);
        boolean critical = acc.getOrDefault(prefix + ".critical",0L) != 0;
        String problem = null;
        if (!acc.containsKey(prefix + ".score100")) problem = "未收到门禁评分";
        else if (in != out + bad) problem = "门禁输入与放行、隔离行数不符";
        else if ("QUARANTINE".equals(action) && !Objects.toString(p.get("quarantineTable"),"").isBlank() && written != bad)
            problem = "隔离表写入 " + written + " 行，应写入 " + bad + " 行";
        String summary = String.format(Locale.ROOT,"门禁评分 %.2f / 阈值 %s，%s %s，放行 %d 行，隔离 %d 行",
                acc.getOrDefault(prefix + ".score100",0L)/100.0, Objects.toString(p.get("scoreThreshold"),"95"),
                action, warn ? "告警" : failed ? "未达标" : "通过", out, bad);
        return new GateReport(summary + (critical ? "，严重规则未通过" : ""), problem, warn);
    }
}
