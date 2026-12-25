package com.datacollect.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * 进程内任务实例终态事件总线：
 * - 为短/中异步任务提供零竞态、零 LLM 轮询的有界事件等待（awaitTerminal）
 * - 同时通过 Spring ApplicationEventPublisher 广播终态事件，供即时对账与站内消息推送消费
 */
@Component
public class TaskInstanceEventBus {

    private static final Logger log = LoggerFactory.getLogger(TaskInstanceEventBus.class);

    private final ApplicationEventPublisher eventPublisher;
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<CompletableFuture<TaskInstanceTerminalEvent>>> waiters =
            new ConcurrentHashMap<>();

    public TaskInstanceEventBus() {
        this(null);
    }

    @Autowired
    public TaskInstanceEventBus(@Autowired(required = false) ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    public void publishTerminal(TaskInstanceTerminalEvent event) {
        if (event == null || event.instanceId() == null) return;
        CopyOnWriteArrayList<CompletableFuture<TaskInstanceTerminalEvent>> list = waiters.remove(event.instanceId());
        if (list != null) {
            for (CompletableFuture<TaskInstanceTerminalEvent> future : list) {
                future.complete(event);
            }
        }
        if (eventPublisher != null) {
            try {
                eventPublisher.publishEvent(event);
            } catch (Exception ex) {
                log.warn("TaskInstanceTerminalEvent listener failed for instanceId={}: {}",
                        event.instanceId(), ex.getMessage());
            }
        }
    }

    /**
     * 零竞态等待任务实例到达终态：
     * 1. 先注册等待句柄；
     * 2. 立即执行一次 dbProbe 检查是否已在注册前完成；
     * 3. 未完成则在有界超时窗口内挂起等待事件唤醒，超时返回 Optional.empty()。
     */
    public Optional<TaskInstanceTerminalEvent> awaitTerminal(
            Long instanceId,
            int timeoutSeconds,
            Supplier<Optional<TaskInstanceTerminalEvent>> dbProbe
    ) {
        if (instanceId == null) return Optional.empty();
        CompletableFuture<TaskInstanceTerminalEvent> future = new CompletableFuture<>();
        CopyOnWriteArrayList<CompletableFuture<TaskInstanceTerminalEvent>> list =
                waiters.computeIfAbsent(instanceId, k -> new CopyOnWriteArrayList<>());
        list.add(future);
        try {
            if (dbProbe != null) {
                Optional<TaskInstanceTerminalEvent> already = dbProbe.get();
                if (already.isPresent()) {
                    return already;
                }
            }
            if (timeoutSeconds <= 0) {
                return Optional.empty();
            }
            TaskInstanceTerminalEvent arrived = future.get(timeoutSeconds, TimeUnit.SECONDS);
            return Optional.ofNullable(arrived);
        } catch (TimeoutException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            return Optional.empty();
        } finally {
            list.remove(future);
            waiters.computeIfPresent(instanceId, (k, v) -> v.isEmpty() ? null : v);
        }
    }

    public boolean hasActiveWaiters(Long instanceId) {
        if (instanceId == null) return false;
        var list = waiters.get(instanceId);
        return list != null && !list.isEmpty();
    }
}
