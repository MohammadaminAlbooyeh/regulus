package group.esploro.regulus.adk.plugins.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.adk.tools.mcp.McpSessionManager;
import com.google.adk.tools.mcp.McpTool;
import com.google.adk.tools.mcp.StreamableHttpServerParameters;
import com.google.genai.types.FunctionDeclaration;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Google ADK's MCP toolsets go through the MCP SDK, which parses every MCP message with Jackson 3
 * (tools.jackson). The Regulus BOM raises Jackson 3 above the version ADK brings in (#426); these
 * tests check that the raised version is the one on the classpath and that the MCP path ADK uses
 * still works with it: the default mapper, JSON-RPC messages, tool listings turned into ADK tools
 * and run through ADK, argument validation and tool results.
 */
class AdkMcpJackson3Test {

    private static final String TOOLS_LIST_RESPONSE = """
            {"jsonrpc":"2.0","id":7,"result":{"tools":[{
              "name":"lookup_account",
              "description":"Looks up an account by IBAN",
              "inputSchema":{"type":"object",
                "properties":{"iban":{"type":"string"},"limit":{"type":"integer"}},
                "required":["iban"]},
              "annotations":{"readOnlyHint":true}
            }]}}
            """;

    @Test
    void jackson3OnTheClasspathIsAtLeastTheBomFloor() {
        // Keep in step with jackson3MinVersion in the root gradle.properties.
        assertAtLeast(tools.jackson.core.json.PackageVersion.VERSION, 3, 1, 7);
        assertAtLeast(tools.jackson.databind.cfg.PackageVersion.VERSION, 3, 1, 7);
    }

    @Test
    void mcpSdkUsesTheJackson3Mapper() {
        assertThat(McpJsonDefaults.getMapper()).isInstanceOf(JacksonMcpJsonMapper.class);
    }

    @Test
    void toolsListResponseBecomesAnAdkToolThatRuns() throws Exception {
        McpJsonMapper mapper = McpJsonDefaults.getMapper();

        McpSchema.JSONRPCMessage message = McpSchema.deserializeJsonRpcMessage(mapper, TOOLS_LIST_RESPONSE);
        assertThat(message).isInstanceOf(McpSchema.JSONRPCResponse.class);
        McpSchema.ListToolsResult result = mapper.convertValue(
                ((McpSchema.JSONRPCResponse) message).result(), McpSchema.ListToolsResult.class);
        assertThat(result.tools()).hasSize(1);
        McpSchema.Tool tool = result.tools().get(0);
        assertThat(tool.annotations().readOnlyHint()).isTrue();

        // The MCP client is a stand-in, so nothing connects to a server.
        McpSyncClient client = mock(McpSyncClient.class);
        when(client.callTool(any(McpSchema.CallToolRequest.class))).thenReturn(
                McpSchema.CallToolResult.builder()
                        .content(List.of(new McpSchema.TextContent("account found")))
                        .isError(false)
                        .build());
        McpSessionManager sessions = new McpSessionManager(
                StreamableHttpServerParameters.builder().url("http://127.0.0.1:1/mcp").build());
        McpTool adkTool = new McpTool(tool, client, sessions);

        assertThat(adkTool.name()).isEqualTo("lookup_account");
        FunctionDeclaration declaration = adkTool.declaration().orElseThrow();
        assertThat(declaration.name()).contains("lookup_account");
        assertThat(declaration.description()).contains("Looks up an account by IBAN");
        assertThat(declaration.parametersJsonSchema()).isPresent();
        assertThat(declaration.parametersJsonSchema().get().toString()).contains("iban");

        Map<String, Object> output =
                adkTool.runAsync(Map.of("iban", "GB82WEST12345698765432"), null).blockingGet();
        assertThat(output.toString()).contains("account found");
    }

    @Test
    void toolArgumentsAreValidatedAgainstTheInputSchema() throws Exception {
        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        McpSchema.JSONRPCResponse response =
                (McpSchema.JSONRPCResponse) McpSchema.deserializeJsonRpcMessage(mapper, TOOLS_LIST_RESPONSE);
        McpSchema.Tool tool = mapper.convertValue(response.result(), McpSchema.ListToolsResult.class)
                .tools().get(0);
        JsonSchemaValidator validator = McpJsonDefaults.getSchemaValidator();

        assertThat(validator.validate(tool.inputSchema(), Map.of("iban", "GB82WEST12345698765432", "limit", 5))
                .valid()).isTrue();
        assertThat(validator.validate(tool.inputSchema(), Map.of("limit", "five")).valid()).isFalse();
    }

    @Test
    void callToolRequestAndResultRoundTrip() throws Exception {
        McpJsonMapper mapper = McpJsonDefaults.getMapper();

        McpSchema.JSONRPCRequest request = new McpSchema.JSONRPCRequest(
                McpSchema.JSONRPC_VERSION, McpSchema.METHOD_TOOLS_CALL, 8,
                new McpSchema.CallToolRequest("lookup_account", Map.of("iban", "GB82WEST12345698765432")));
        McpSchema.JSONRPCMessage readBack =
                McpSchema.deserializeJsonRpcMessage(mapper, mapper.writeValueAsString(request));
        assertThat(readBack).isInstanceOf(McpSchema.JSONRPCRequest.class);
        McpSchema.CallToolRequest call = mapper.convertValue(
                ((McpSchema.JSONRPCRequest) readBack).params(), McpSchema.CallToolRequest.class);
        assertThat(call.name()).isEqualTo("lookup_account");
        assertThat(call.arguments()).containsEntry("iban", "GB82WEST12345698765432");

        McpSchema.CallToolResult result = McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("account found")))
                .isError(false)
                .build();
        McpSchema.CallToolResult resultBack =
                mapper.readValue(mapper.writeValueAsString(result), McpSchema.CallToolResult.class);
        assertThat(resultBack.isError()).isFalse();
        assertThat(resultBack.content()).singleElement()
                .isInstanceOfSatisfying(McpSchema.TextContent.class,
                        text -> assertThat(text.text()).isEqualTo("account found"));
    }

    private static void assertAtLeast(tools.jackson.core.Version version, int major, int minor, int patch) {
        int[] actual = {version.getMajorVersion(), version.getMinorVersion(), version.getPatchLevel()};
        int[] floor = {major, minor, patch};
        assertThat(java.util.Arrays.compare(actual, floor))
                .as("%s is below %d.%d.%d", version, major, minor, patch)
                .isGreaterThanOrEqualTo(0);
    }
}
