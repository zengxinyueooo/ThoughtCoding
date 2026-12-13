package com.thoughtcoding.mcp;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MCPClientTest {

    private MCPClient fixture(java.io.BufferedReader reader, java.io.StringWriter out) throws Exception {
        MCPClient client = new MCPClient("synthetic");
        for (var entry : java.util.Map.<String, Object>of("initialized", true, "reader", reader,
                "writer", new java.io.BufferedWriter(out)).entrySet()) {
            var field = MCPClient.class.getDeclaredField(entry.getKey());
            field.setAccessible(true);
            field.set(client, entry.getValue());
        }
        return client;
    }

    @Test void toolBusinessErrorMustNotBecomeSuccessfulContent() throws Exception {
        var output = new java.io.StringWriter();
        var input = new java.io.BufferedReader(new java.io.StringReader("")) {
            private java.io.StringReader response;
            @Override public int read() throws java.io.IOException {
                if (response == null) {
                    String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(output.toString()).get("id").asText();
                    response = new java.io.StringReader("{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                            + "\",\"result\":{\"isError\":true,\"content\":\"failed\"}}\n");
                }
                return response.read();
            }
        };
        var client = fixture(input, output);
        var error = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> client.callTool("test", java.util.Map.of()));
        assertTrue(error.getMessage().contains("MCP tool error"));
    }

    @Test void ignoreNotificationsAndStaleRepliesWithinOneDeadline() throws Exception {
        String stream = """
                {"jsonrpc":"2.0","method":"notifications/message"}
                {"jsonrpc":"2.0","id":"old","result":"stale"}
                {"jsonrpc":"2.0","id":"current","result":"accepted"}
                """;
        var client = fixture(new java.io.BufferedReader(new java.io.StringReader(stream)), new java.io.StringWriter());
        org.junit.jupiter.api.Assertions.assertEquals("accepted", client.readResponse("current", 500).getResult());
    }

    @Test void partialFrameDoesNotBlockPastDeadline() throws Exception {
        var pipe = new java.io.PipedReader();
        try (var writer = new java.io.PipedWriter(pipe)) {
            writer.write("{");
            var client = fixture(new java.io.BufferedReader(pipe), new java.io.StringWriter());
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
                var error = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                        () -> client.readResponse("current", 50));
                assertTrue(error.getMessage().contains("超时"));
            });
        }
    }

    @Test
    void resolvesNpxLauncherOnWindowsWhenItIsInstalled() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return;
        }

        String resolved = MCPClient.resolveExecutable("npx");

        assertTrue(resolved.toLowerCase(Locale.ROOT).endsWith("npx.cmd"),
                () -> "Expected npx.cmd but resolved: " + resolved);
    }
}
