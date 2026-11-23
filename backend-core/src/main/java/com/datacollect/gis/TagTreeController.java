package com.datacollect.gis;

import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/tags")
public class TagTreeController {
    private final JdbcTemplate jdbc;

    public TagTreeController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/tree")
    public Result<List<Map<String, Object>>> getTree(@RequestParam(required = false) Long ontologyId) {
        List<Map<String, Object>> rows;
        if (ontologyId != null) {
            rows = jdbc.queryForList(
                    "SELECT * FROM ont_tag_tree WHERE ontology_id = ? OR ontology_id IS NULL ORDER BY sort_order ASC, id ASC",
                    ontologyId);
        } else {
            rows = jdbc.queryForList("SELECT * FROM ont_tag_tree ORDER BY sort_order ASC, id ASC");
        }
        Map<Long, Map<String, Object>> map = new LinkedHashMap<>();
        List<Map<String, Object>> roots = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> node = new LinkedHashMap<>(r);
            node.put("title", r.get("name"));
            node.put("value", r.get("full_path"));
            node.put("key", r.get("id"));
            node.put("children", new ArrayList<Map<String, Object>>());
            map.put(((Number) r.get("id")).longValue(), node);
        }
        for (Map<String, Object> node : map.values()) {
            Object pid = node.get("parent_id");
            if (pid == null) {
                roots.add(node);
            } else {
                Map<String, Object> parent = map.get(((Number) pid).longValue());
                if (parent != null) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> children = (List<Map<String, Object>>) parent.get("children");
                    children.add(node);
                } else {
                    roots.add(node);
                }
            }
        }
        return Result.ok(roots);
    }

    @PostMapping
    public Result<Map<String, Long>> create(@RequestBody Map<String, Object> body) {
        String name = body.get("name") == null ? "" : body.get("name").toString().trim();
        if (name.isBlank()) throw new BusinessException("标签名不能为空");
        Long ontId = body.get("ontologyId") != null && !body.get("ontologyId").toString().isBlank()
                ? Long.parseLong(body.get("ontologyId").toString()) : null;
        Long parentId = body.get("parentId") != null && !body.get("parentId").toString().isBlank()
                ? Long.parseLong(body.get("parentId").toString()) : null;
        String color = body.get("color") != null ? body.get("color").toString() : "#0F4C81";
        String fullPath = name;
        if (parentId != null) {
            List<String> p = jdbc.queryForList("SELECT full_path FROM ont_tag_tree WHERE id = ?", String.class, parentId);
            if (!p.isEmpty()) fullPath = p.get(0) + "/" + name;
        }
        Long id = jdbc.queryForObject(
                "INSERT INTO ont_tag_tree (ontology_id, parent_id, name, full_path, color) VALUES (?, ?, ?, ?, ?) RETURNING id",
                Long.class, ontId, parentId, name, fullPath, color);
        return Result.ok(Map.of("id", id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        jdbc.update("DELETE FROM ont_tag_tree WHERE id = ?", id);
        return Result.ok();
    }
}
