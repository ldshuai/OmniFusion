-- PostgreSQL V35+。面向有权查看运行状态的运维用户，不输出原文、工具参数或凭据。
BEGIN READ ONLY;
SET LOCAL statement_timeout='15s';

WITH heads AS (
    SELECT DISTINCT ON (conversation_id) conversation_id,created_at
    FROM ai_conversation_inbox WHERE status='queued' ORDER BY conversation_id,seq
)
SELECT s.state,s.reason,count(*) AS queues,max(now()-h.created_at) AS oldest_head
FROM heads h JOIN ai_inbox_schedule s USING(conversation_id)
GROUP BY s.state,s.reason ORDER BY oldest_head DESC;

SELECT count(*) AS placed,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY d.created_at-i.created_at) AS enqueue_to_dispatch_p95
FROM ai_conversation_inbox i JOIN ai_run_dispatch d ON i.dispatched_run_id=d.run_id
WHERE i.admission='queued' AND i.created_at>=now()-interval '24 hours';

SELECT d.run_id,d.origin,d.state,d.interaction_state,d.attempt,d.generation,
       d.next_at,d.lease_until,d.last_error,now()-d.created_at AS age
FROM ai_run_dispatch d
WHERE d.state NOT IN ('settled','cancelled') OR d.interaction_state<>'clear'
ORDER BY d.created_at LIMIT 100;

SELECT action,result->>'stopState' AS stop_state,count(*) AS pending,
       max(now()-created_at) AS oldest
FROM ai_control_request WHERE result->>'stopState' IN ('requested','unknown')
GROUP BY action,result->>'stopState';

-- 正常时以下查询不返回记录。历史运行没有派发台账，不能据此补发。
SELECT i.id AS entry_id,i.dispatched_run_id AS run_id
FROM ai_conversation_inbox i
LEFT JOIN ai_run r ON i.dispatched_run_id=r.id
LEFT JOIN ai_run_dispatch d ON r.id=d.run_id
WHERE i.dispatched_run_id IS NOT NULL AND
      (d.run_id IS NULL OR i.conversation_id<>d.conversation_id OR i.owner_id<>d.owner_id
       OR (r.state<>'running' AND i.status='placed') OR (i.status='done' AND i.answer_message_id IS DISTINCT FROM r.answer_message_id))
LIMIT 100;

SELECT upstream_run_id,count(*) FROM ai_run_dispatch WHERE upstream_run_id IS NOT NULL
GROUP BY upstream_run_id HAVING count(*)>1 LIMIT 100;
COMMIT;
