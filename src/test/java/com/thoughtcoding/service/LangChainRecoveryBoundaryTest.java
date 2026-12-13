package com.thoughtcoding.service;

import com.thoughtcoding.config.AppConfig;
import com.thoughtcoding.core.CancelToken;
import com.thoughtcoding.model.ChatMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class LangChainRecoveryBoundaryTest {
    private final StreamingChatModel model = mock(StreamingChatModel.class);
    private final CancelToken token = new CancelToken();
    private final ChatResponse lateResponse = mock(ChatResponse.class);
    private final List<String> displayed = new ArrayList<>();
    private final List<ChatMessage> history = new ArrayList<>(List.of(new ChatMessage("user", "test")));

    @Test void abandonedRequestCannotDeliverLateMessagesOrTools() {
        invoke(handler -> {
            token.cancel();
            handler.onPartialResponse("late text");
            handler.onCompleteResponse(lateResponse);
            handler.onError(new IllegalStateException("late error"));
        });
        assertTrue(displayed.isEmpty());
    }

    @Test void failedAttemptCannotLaterDeliverAResponseDuringRetry() {
        invoke(handler -> {
            handler.onError(new IllegalStateException("429 rate limit"));
            try {
                handler.onCompleteResponse(lateResponse);
                handler.onPartialResponse("late text");
            } finally {
                token.cancel(); // Stop the scheduled retry without waiting for the backoff.
            }
        });
        assertEquals(1, displayed.size());
        assertTrue(displayed.getFirst().contains("重试"));
    }

    @Test void alreadyCancelledRequestNeverStarts() {
        token.cancel();
        invoke(handler -> fail("Cancelled request reached the provider"));
        verifyNoInteractions(model);
        assertTrue(displayed.isEmpty());
    }

    private void invoke(Consumer<StreamingChatResponseHandler> attempt) {
        var config = new AppConfig();
        var settings = new AppConfig.ModelConfig();
        settings.setName("test");
        config.setModels(Map.of("test", settings));
        config.setDefaultModel("test");
        var service = new LangChainService(config, null, null, model);
        service.setMessageHandler(message -> displayed.add(message.getContent()));
        service.setToolCallHandler(call -> fail("Unexpected tool call"));
        doAnswer(inv -> {
            attempt.accept(inv.getArgument(1));
            return null;
        }).when(model).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        service.streamingChat(null, history, "test", token, null);
        assertEquals(1, history.size());
        assertFalse(service.isGenerating());
        verifyNoInteractions(lateResponse);
    }
}
