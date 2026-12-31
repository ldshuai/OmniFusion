package com.datacollect.ai.conversation;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationStreamTest {
    @Test
    void disconnectedSubscriberDoesNotFailCancellationOrCompleteTwice() throws IOException {
        SseEmitter stale = mock(SseEmitter.class);
        doThrow(new IOException("Broken pipe"), new IllegalStateException("Already closed"))
                .when(stale).send(any(SseEmitter.SseEventBuilder.class));

        assertFalse(ConversationService.sendSse(stale, 1, "run.failed", "{}"));
        assertFalse(ConversationService.sendSse(stale, 2, "run.failed", "{}"));
        verify(stale, never()).complete();
        assertTrue(ConversationService.sendSse(mock(SseEmitter.class), 1, "run.failed", "{}"));
    }

    @Test
    void separatesPostToolTextDeltaWithParagraphBreak() {
        StringBuilder buf = new StringBuilder("我先核实数据源。");
        assertEquals("\n\n核实完成。", ConversationService.separatePostToolDelta(buf, "核实完成。", true));
        assertEquals("继续流式输出", ConversationService.separatePostToolDelta(buf, "继续流式输出", false));
        assertEquals("\n已有换行", ConversationService.separatePostToolDelta(buf, "\n已有换行", true));

        StringBuilder endsWithNewline = new StringBuilder("前文\n");
        assertEquals("后文", ConversationService.separatePostToolDelta(endsWithNewline, "后文", true));

        StringBuilder empty = new StringBuilder();
        assertEquals("首段", ConversationService.separatePostToolDelta(empty, "首段", true));
    }
}
