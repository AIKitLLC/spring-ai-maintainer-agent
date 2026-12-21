/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.springaimaintainer;

import net.aikit.springaimaintainer.codegraph.RulCodegraphStdioClient;
import net.aikit.springaimaintainer.mcp.OsmMcpServer;
import net.aikit.springaimaintainer.util.MiniJson;
import net.aikit.springaimaintainer.util.SecretRedactor;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OsmMcpServerAndCodegraphTest {

    @Test
    void inboundMcpServerExposesAndExecutesAllSixOsmTools() {
        var server = new OsmMcpServer(Path.of("."), Map.of());

        String initResp = server.handleMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
        var initResult = MiniJson.asObject(MiniJson.parseObject(initResp).get("result"));
        assertEquals("2025-06-18", initResult.get("protocolVersion"));

        assertNull(server.handleMessage("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));

        String listResp = server.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        List<Object> tools = MiniJson.asList(MiniJson.asObject(MiniJson.parseObject(listResp).get("result")).get("tools"));
        assertEquals(6, tools.size());

        long id = 10;
        for (String tool : OsmMcpServer.EXPOSED_TOOLS) {
            String callResp = server.handleMessage(MiniJson.stringify(Map.of(
                    "jsonrpc", "2.0",
                    "id", id++,
                    "method", "tools/call",
                    "params", Map.of("name", tool, "arguments", Map.of())
            )));
            var result = MiniJson.asObject(MiniJson.parseObject(callResp).get("result"));
            assertFalse(MiniJson.asBoolean(result.get("isError"), true), "Tool failed: " + tool);
        }
    }

    @Test
    void secretRedactorScrubsCredentialEnvVars() {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("DEEPSEEK_API_KEY", "val-1");
        env.put("GITHUB_TOKEN", "val-2");
        env.put("DB_PASSWORD", "val-3");
        SecretRedactor.scrubEnvironment(env);
        assertEquals(Map.of("PATH", "/usr/bin"), env);
    }

    @Test
    void liveRuliteMcpScanIncludesBlastRadiusLookupAndSemanticSearch(@TempDir Path tempDir) throws Exception {
        Path binary = RulCodegraphStdioClient.defaultBinaryPath();
        Assumptions.assumeTrue(Files.isExecutable(binary), "rulite-mcp not installed at " + binary);

        Path srcDir = Path.of("src/main/java").toAbsolutePath().normalize();
        Path receiptPath = tempDir.resolve("codegraph-receipt.json");
        try (RulCodegraphStdioClient client = RulCodegraphStdioClient.start(binary, Duration.ofSeconds(20))) {
            Map<String, Object> receipt = client.scanAndWriteReceipt(
                    "spring-ai", "jvm-java", srcDir,
                    "ToolCallingAdvisor SystemMessage StreamAdvisor",
                    "SpringAiAdvisorDogfoodHarness",
                    5, 1, 120, 2, receiptPath
            );
            assertTrue(MiniJson.asBoolean(receipt.get("passed"), false), "Receipt failed: " + receipt);
            assertEquals("1.0", receipt.get("schema_version"));
            assertEquals("spring-ai", receipt.get("project"));
            assertTrue(MiniJson.asInt(receipt.get("ingested_nodes"), 0) > 0);
            assertTrue(MiniJson.asInt(receipt.get("codegraph_calls"), 0) >= 3);
            assertEquals(1, client.semanticSearchCalls());
            assertTrue(Files.exists(receiptPath));
        }
    }
}
