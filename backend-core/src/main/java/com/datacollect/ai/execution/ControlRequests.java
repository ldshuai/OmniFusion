package com.datacollect.ai.execution;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Service
public class ControlRequests {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ControlRequests(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    private String digest(Map<String,Object> input) {
        try {
            var bytes = mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(input);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalArgumentException("控制参数无效", ex);
        }
    }

    private String json(Map<String,Object> value) {
        try { return mapper.writeValueAsString(value); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    public Map<String,Object> read(Object value) {
        try { return mapper.readValue(value.toString(), new TypeReference<>() {}); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String,Object> replay(Long owner, UUID id, String action, String target, Map<String,Object> body) {
        // Serialize even when the request row does not exist yet.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", owner + "/" + id);
        var rows = jdbc.queryForList("SELECT * FROM ai_control_request WHERE owner_id=? AND request_id=?", owner,id);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        if (!action.equals(row.get("action")) || !target.equals(row.get("target"))
                || !digest(body).equals(row.get("input_digest")))
            throw new BusinessException(409,"该请求编号已用于其他操作或参数");
        return read(row.get("result"));
    }

    public void record(Long owner, UUID id, String action, String target, Map<String,Object> body,
                       UUID conversation, UUID run, UUID plan, UUID execution, Map<String,Object> result) {
        jdbc.update("""
                INSERT INTO ai_control_request(owner_id,request_id,action,target,input_digest,
                  conversation_id,run_id,plan_id,execution_id,operation_id,result) VALUES(?,?,?,?,?,?,?,?,?,?,?::jsonb)
                """,owner,id,action,target,digest(body),conversation,run,plan,execution,
                "instance_stop".equals(action) ? UUID.fromString(body.get("operationId").toString()) : null,json(result));
    }

    public void update(Long owner, UUID id, Map<String,Object> result) {
        jdbc.update("UPDATE ai_control_request SET result=?::jsonb,updated_at=now() WHERE owner_id=? AND request_id=?",
                json(result),owner,id);
    }
}
