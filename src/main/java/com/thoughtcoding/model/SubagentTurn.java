package com.thoughtcoding.model;

import java.util.Collections;
import java.util.List;

/**
 * 主、子 Agent 共同使用的模型回合结果：模型这一轮产出的文本 + 它请求的工具调用。
 *
 * <p>由 {@code AIService.chatOnceForSubagent} 返回，供 {@code SubAgent} 循环判断：
 * {@link #hasToolCalls()} 为 false → 本轮 {@link #text} 即最终结论；
 * 否则逐个执行 {@link #toolCalls} 后再问下一轮。
 */
public class SubagentTurn {

    private final String text;
    private final List<ToolCallRef> toolCalls;
    private final boolean failed;

    public SubagentTurn(String text, List<ToolCallRef> toolCalls) {
        this(text, toolCalls, false);
    }

    private SubagentTurn(String text, List<ToolCallRef> toolCalls, boolean failed) {
        this.text = text == null ? "" : text;
        this.toolCalls = toolCalls == null ? Collections.emptyList() : List.copyOf(toolCalls);
        this.failed = failed;
    }

    public static SubagentTurn failure(String message) {
        return new SubagentTurn(message, Collections.emptyList(), true);
    }

    public boolean isFailed() { return failed; }

    public String getText() {
        return text;
    }

    public List<ToolCallRef> getToolCalls() {
        return toolCalls;
    }

    /** Build paired assistant history and executable calls from the same response. */
    public List<ToolCall> appendTo(List<ChatMessage> history) {
        if (failed || (!hasToolCalls() && text.isBlank())) throw new IllegalStateException("模型未返回完整答复");
        if (!hasToolCalls()) {
            history.add(new ChatMessage("assistant", text));
            return List.of();
        }
        var calls = toolCalls.stream().map(ref -> new ToolCall(ref.getName(), parse(ref.getArguments()),
                null, false, 0, false, ref.getId())).toList();
        history.add(ChatMessage.assistantWithToolCalls(text, toolCalls));
        return calls;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static java.util.Map<String,Object> parse(String json) {
        if (json == null || json.isBlank()) return java.util.Map.of();
        try {
            return JSON.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (java.io.IOException invalid) {
            return java.util.Map.of("input", json);
        }
    }

    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }
}
