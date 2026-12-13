package com.thoughtcoding.core;

import com.thoughtcoding.config.AppConfig;
import com.thoughtcoding.mcp.MCPClient;
import com.thoughtcoding.service.*;
import com.thoughtcoding.model.*;
import com.thoughtcoding.task.*;
import com.thoughtcoding.tool.ToolRegistry;
import com.thoughtcoding.ui.ThoughtCodingUI;
import com.thoughtcoding.security.Sandbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.nio.file.*;
import java.net.InetSocketAddress;
import java.io.*;
import java.sql.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static java.nio.charset.StandardCharsets.UTF_8;

// Synthetic inputs only. No model credentials or remote network required.
// The regression assertions describe the intended behavior. The storage probe also checks growth and round-trip fidelity.
public class ArchitectureProbeTest {
    @TempDir Path dir;

    @Test void pauseBeforeModelReply() throws Exception {
        try (var scope = Sandbox.enterWorkspace(dir)) {
            var config = new AppConfig();
            var modelConfig = new AppConfig.ModelConfig();
            modelConfig.setName("synthetic");
            modelConfig.setApiKey("synthetic-test-only");
            modelConfig.setBaseURL("http://127.0.0.1:1/v1");
            modelConfig.setMaxTokens(123);
            config.setModels(Map.of("test-model",modelConfig));
            config.setDefaultModel("test-model");
            var tasks = new TaskService(new TaskStore(dir.resolve("tasks")));
            var model = mock(StreamingChatModel.class);
            var ai = new LangChainService(config, null, null, model);
            var token = new CancelToken();
            var calls = new AtomicInteger();
            doAnswer(inv -> {
                if (calls.incrementAndGet() == 1) {
                    StreamingChatResponseHandler h = inv.getArgument(1);
                    h.onPartialResponse("unfinished");
                    token.pause();
                }
                else {
                    StreamingChatResponseHandler h = inv.getArgument(1);
                    h.onCompleteResponse(dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(dev.langchain4j.data.message.AiMessage.from("reply")).build());
                }
                return null;
            }).when(model).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
            var ui = mock(ThoughtCodingUI.class);
            var executor = new SubAgentExecutor(1, ui);
            try {
                var context = new ThoughtCodingContext.Builder().appConfig(config).aiService(ai)
                    .ui(ui).toolRegistry(new ToolRegistry(null)).taskService(tasks)
                    .contextManager(mock(ContextManager.class)).sessionService(mock(SessionService.class))
                    .performanceMonitor(new PerformanceMonitor()).subAgentExecutor(executor).build();
                var loop = new AgentLoop(context, "session", "test-model");
                loop.processInput("objective", token);
                var id = loop.getActiveTaskId();
                var paused = tasks.store().load(id);
                assertEquals(TaskStatus.PAUSED, paused.task().status());
                boolean ok = loop.resumeTask(id, new CancelToken());
                var after = tasks.store().load(id);
                long replies = after.messages().stream().filter(m -> "assistant".equals(m.role())).count();
                System.out.printf("PROBE pause=%s resume=%s phase=%s reason=%s requests=%d replies=%d%n",
                    paused.phase(), ok, after.phase(), after.task().stopReason(), calls.get(), replies);
                assertEquals(ExecutionCheckpoint.Phase.BEFORE_MODEL, paused.phase());
                assertTrue(ok);
                assertEquals(1, after.messages().stream().filter(m -> "user".equals(m.role())).count());
                assertEquals(2, calls.get(), "Unanswered request must run again on resume");
                assertEquals(1, replies);
                assertTrue(after.messages().stream().noneMatch(msg -> msg.content() != null
                        && (msg.content().contains("unfinished") || msg.content().contains("<task-state>"))));
            } finally { executor.shutdown(); }
        }
    }

    static List<ChatMessage> batch(int count, int size) {
        var messages = new ArrayList<ChatMessage>();
        var refs = new ArrayList<ToolCallRef>();
        for (int i=0; i<count; i++) refs.add(new ToolCallRef("call"+i, "read", "{}"));
        messages.add(new ChatMessage("user", "objective"));
        messages.add(ChatMessage.assistantWithToolCalls("", refs));
        for (var ref: refs) messages.add(ChatMessage.toolResult(ref.getId(), "read", "X".repeat(size)));
        return messages;
    }

    @Test void oversizedBatchWithTaskSummary() {
        try (var scope = Sandbox.enterWorkspace(dir)) {
            verifyOversizedBatch();
        }
    }

    private void verifyOversizedBatch() {
        var cfg = new AppConfig();
        var ai = new AppConfig.AIConfig();
        ai.setMaxContextTokens(120000); // Keep L4 out of this L3 test.
        ai.setMaxToolResultBytes(200000);
        ai.setPerResultPersistBytes(30000);
        cfg.setAi(ai);
        var cm = new ContextManager(cfg, null, null);
        var messages = batch(2, 110000);
        int plain = persisted(cm.getContextForAI(messages));
        messages.add(new ChatMessage("user", "<task-state>objective</task-state>"));
        int summary = persisted(cm.getContextForAI(messages));
        System.out.printf("PROBE persisted plain=%d withTaskSummary=%d%n", plain, summary);
        assertEquals(1, plain);
        assertEquals(plain, summary);
        assertTrue(Files.isDirectory(dir.resolve("transcripts/persisted")));
    }
    static int persisted(List<ChatMessage> messages) {
        return (int) messages.stream().filter(ChatMessage::isToolMessage)
                .filter(m -> m.getContent().startsWith("<persisted-output ")).count();
    }

    @Test void fourUnreadResults() {
        var cm = new ContextManager(new AppConfig(), null, null);
        var messages = batch(4, 500);
        messages.add(new ChatMessage("user", "<task-state>objective</task-state>"));
        long full = cm.getContextForAI(messages).stream().filter(ChatMessage::isToolMessage)
            .filter(m -> m.getContent().length()==500).count();
        System.out.println("PROBE unread intact=" + full + "/4");
        assertEquals(4, full);
    }

    @Test void mcpUnexpectedReply() throws Exception {
        var client = new MCPClient("synthetic");
        String line = "{\"jsonrpc\":\"2.0\",\"id\":\"previous-call\",\"result\":{\"content\":\"OLD\"}}\n";
        var wire = new StringWriter();
        for (var entry : Map.<String,Object>of("initialized", true,
            "reader", new BufferedReader(new StringReader(line)), "writer", new BufferedWriter(wire)).entrySet()) {
            var f = MCPClient.class.getDeclaredField(entry.getKey());
            f.setAccessible(true);
            f.set(client,entry.getValue());
        }
        Object reply;
        try { reply = client.callTool("newCall", Map.of()); }
        catch(IOException e) { return; } // Explicit rejection is acceptable.
        var id = new ObjectMapper().readTree(wire.toString()).path("id").asText();
        assertNotEquals("previous-call", id);
        System.out.println("PROBE mcp mismatched id accepted content=" + reply);
        assertNotEquals("OLD",reply);
    }

    @Test void selectedModelOnWire() throws Exception {
        var body = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            try(exchange) {
                body.set(new String(exchange.getRequestBody().readAllBytes(),UTF_8));
                byte[] bytes = ("data: {\"id\":\"reply\",\"object\":\"chat.completion.chunk\",\"created\":1234,\"model\":\"probe\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").getBytes(UTF_8);
                exchange.getResponseHeaders().add("Content-Type","text/event-stream");
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var cfg = new AppConfig();
            Map<String, AppConfig.ModelConfig> models = new HashMap<>();
            for (String key: List.of("A","B")) {
                var m = new AppConfig.ModelConfig();
                m.setName("model-"+key);
                m.setBaseURL("http://127.0.0.1:"+server.getAddress().getPort()+"/v1");
                m.setApiKey("synthetic-test-only");
                m.setMaxTokens(key.equals("A") ? 321 : 654);
                models.put(key,m);
            }
            cfg.setDefaultModel("A"); cfg.setModels(models);
            var ai = new LangChainService(cfg,null,null);
            ai.setMessageHandler(ignored -> {});
            ai.setToolCallHandler(ignored -> {});
            ai.streamingChat(null,new ArrayList<>(List.of(new ChatMessage("user","test"))),"B", new CancelToken(),null);
            var json = new ObjectMapper().readTree(body.get());
            System.out.println("PROBE selected=B sent="+json.get("model")+" max_tokens="+json.get("max_tokens"));
            assertEquals("model-B",json.path("model").asText());
            assertEquals(654,json.path("max_tokens").asInt());
            body.set(null);
            assertThrows(IllegalArgumentException.class, () -> ai.streamingChat(null, new ArrayList<>(),
                    "missing", new CancelToken(), null));
            assertNull(body.get());
        } finally { server.stop(0); }
    }

    @Test void subagentUsesSelectedModelAndBudgetsTemporaryReminders() throws Exception {
        var config = new AppConfig();
        var model = new AppConfig.ModelConfig();
        model.setName("test-child");
        model.setMaxTokens(321);
        config.setDefaultModel("B");
        config.setModels(Map.of("B",model));
        var cm = mock(ContextManager.class);
        var history = List.of(new ChatMessage("user", "durable"));
        when(cm.getContextForAI(eq(history), anyInt(), eq("B"))).thenReturn(history);
        var client = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            ChatRequest request = inv.getArgument(0);
            assertEquals(3, request.messages().size());
            StreamingChatResponseHandler handler = inv.getArgument(1);
            handler.onCompleteResponse(dev.langchain4j.model.chat.response.ChatResponse.builder()
                    .aiMessage(dev.langchain4j.data.message.AiMessage.from("answer")).build());
            return null;
        }).when(client).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        var ai = new LangChainService(config, null, cm, client);
        var request = new AIService.TurnRequest("B", true, "system", history, List.of("R".repeat(400)), null);
        assertEquals("answer", ai.nextTurn(request, ignored -> {}, new CancelToken()).getText());
        verify(cm).getContextForAI(eq(history), intThat(n -> n >= 421), eq("B"));
        assertEquals(1, history.size());
    }

    @Test void noAdapterImportsFromCore() throws Exception {
        Path base = Path.of("src/main/java/com/thoughtcoding");
        for (String layer : List.of("task","execution","service","observability")) {
            try (var files = Files.walk(base.resolve(layer))) {
                for (var file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    assertFalse(Files.readString(file).contains("com.thoughtcoding.core."), file.toString());
                }
            }
        }
    }

    @Test void checkpointGrowth() throws Exception {
        try(var scope = Sandbox.enterWorkspace(dir)) {
            var store = new TaskStore(dir.resolve("tasks"));
            var tasks = new TaskService(store);
            var history = new ArrayList<>(List.of(new ChatMessage("user","objective")));
            String id = tasks.create("session",null,"objective",history);
            try (var run = tasks.open(id,"session",false)) {
                for (int i=1; i<=50; i++) {
                    String pid = "id" + i;
                    var call = new ToolCall("read",Map.of(),null,false,0,false,pid);
                    history.add(ChatMessage.assistantWithToolCalls("",List.of(new ToolCallRef(pid,"read","{}"))));
                    run.boundary(ExecutionCheckpoint.Phase.BEFORE_MODEL,history.subList(0,history.size()-1),i-1,0,false);
                    run.prepare(List.of(call),history);
                    String invocation = run.checkpoint().batch().getFirst();
                    run.started(invocation);
                    String data = "%04d".formatted(i) + "X".repeat(8188);
                    run.complete(invocation,ToolOutcome.executed(ToolResult.success(data,0)),false);
                    history.add(ChatMessage.toolResult(pid,"read",data));
                    run.boundary(ExecutionCheckpoint.Phase.TOOLS,history,i-1,0,false);
                    run.boundary(ExecutionCheckpoint.Phase.BEFORE_MODEL,history,i,0,false);
                    if (i == 10 || i == 20 || i == 50) {
                        var restarted = new TaskStore(dir.resolve("tasks"));
                        assertEquals(run.checkpoint(), restarted.load(id));
                        try(var c=DriverManager.getConnection("jdbc:sqlite:"+store.databasePath());
                            var s=c.createStatement();
                            var r=s.executeQuery("SELECT count(*),sum(length(cast(checkpoint_json as blob))),max(length(cast(checkpoint_json as blob))) FROM checkpoints")) {
                            assertTrue(r.next());
                            try (var bodies = c.createStatement();
                                 var n = bodies.executeQuery("SELECT count(*) FROM checkpoint_bodies")) {
                                assertTrue(n.next());
                                assertEquals(i, n.getInt(1), "one unique body per round");
                            }
                            assertTrue(r.getLong(2) < 65536L * i, "regression to full history snapshots");
                            System.out.printf("PROBE rounds=%d payload=%d versions=%d jsonBytes=%d largest=%d dbBytes=%d%n",
                                i,i*8192,r.getInt(1),r.getLong(2),r.getLong(3),Files.size(store.databasePath()));
                        }
                    }
                }
            }
        }
    }
}
