/*
 * Copyright 2025-2026 the original author or authors.
 */

package io.modelcontextprotocol.common;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.McpTestRequestRecordingServletFilter;
import io.modelcontextprotocol.server.transport.TomcatTestUtil;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.LifecycleState;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.type;
import static org.awaitility.Awaitility.await;

class HttpClientStreamableHttpVersionNegotiationIntegrationTests {

	private static Tomcat tomcat;

	private static final int PORT = TomcatTestUtil.findAvailablePort();

	private static final McpTestRequestRecordingServletFilter requestRecordingFilter = new McpTestRequestRecordingServletFilter();

	private static final HttpServletStreamableServerTransportProvider transport = HttpServletStreamableServerTransportProvider
		.builder()
		// The MCP-Protocol-Version header may legitimately be absent on initialize
		// requests, so a missing header must not break context extraction.
		.contextExtractor(req -> McpTransportContext
			.create(Map.of("protocol-version", Objects.requireNonNullElse(req.getHeader("MCP-protocol-version"), ""))))
		.build();

	private final McpSchema.Tool toolSpec = McpSchema.Tool.builder("test-tool")
		.description("return the protocol version used")
		.build();

	private final BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> toolHandler = (
			exchange, request) -> McpSchema.CallToolResult.builder()
				.addTextContent(exchange.transportContext().get("protocol-version").toString())
				.isError(false)
				.build();

	private final McpSyncServer mcpServer = McpServer.sync(transport)
		.capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
		.tools(McpServerFeatures.SyncToolSpecification.builder().tool(toolSpec).callHandler(toolHandler).build())
		.build();

	@BeforeAll
	static void startTomcat() {
		tomcat = TomcatTestUtil.createTomcatServer("", PORT, transport, requestRecordingFilter);
		try {
			tomcat.start();
			assertThat(tomcat.getServer().getState()).isEqualTo(LifecycleState.STARTED);
		}
		catch (Exception e) {
			throw new RuntimeException("Failed to start Tomcat", e);
		}
	}

	@AfterAll
	static void stopTomcat() {
		if (tomcat != null) {
			try {
				tomcat.stop();
				tomcat.destroy();
			}
			catch (LifecycleException e) {
				throw new RuntimeException("Failed to stop Tomcat", e);
			}
		}
	}

	@BeforeEach
	void setUp() {
		requestRecordingFilter.clear();
	}

	@Test
	void usesLatestVersion() {
		try (var client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + PORT).build())
			.build()) {
			client.initialize();
			McpSchema.CallToolResult response = client
				.callTool(McpSchema.CallToolRequest.builder("test-tool").arguments(Map.of()).build());

			// The GET /mcp stream is opened asynchronously once the version is
			// negotiated, so wait for it to be recorded before asserting.
			await().atMost(Duration.ofSeconds(5))
				.untilAsserted(
						() -> assertThat(requestRecordingFilter.getCalls()).filteredOn(c -> "GET".equals(c.method()))
							.hasSize(1));

			var calls = requestRecordingFilter.getCalls();

			assertThat(calls).filteredOn(c -> !c.body().contains("\"method\":\"initialize\""))
				// GET /mcp ; POST notification/initialized ; POST tools/call
				.hasSize(3)
				.map(McpTestRequestRecordingServletFilter.Call::headers)
				.allSatisfy(headers -> assertThat(headers).containsEntry("mcp-protocol-version",
						ProtocolVersions.MCP_2025_11_25));

			assertThat(response).isNotNull();
			assertThat(response.content()).hasSize(1)
				.first()
				.extracting(McpSchema.TextContent.class::cast)
				.extracting(McpSchema.TextContent::text)
				.isEqualTo(ProtocolVersions.MCP_2025_11_25);
		}

	}

	@Test
	void usesServerSupportedVersion() {
		var transport = HttpClientStreamableHttpTransport.builder("http://localhost:" + PORT)
			.supportedProtocolVersions(List.of(ProtocolVersions.MCP_2025_11_25, "2263-03-18"))
			.build();
		try (var client = McpClient.sync(transport).build()) {
			client.initialize();
			McpSchema.CallToolResult response = client
				.callTool(McpSchema.CallToolRequest.builder("test-tool").arguments(Map.of()).build());

			// Initialize tells the server the Client's latest supported version; the
			// GET /mcp stream is opened after negotiation, so it carries the negotiated
			// version rather than the client's latest one.
			await().atMost(Duration.ofSeconds(5))
				.untilAsserted(
						() -> assertThat(requestRecordingFilter.getCalls()).filteredOn(c -> "GET".equals(c.method()))
							.hasSize(1));

			var calls = requestRecordingFilter.getCalls();
			assertThat(calls).filteredOn(c -> !c.body().contains("\"method\":\"initialize\""))
				// GET /mcp ; POST notification/initialized ; POST tools/call
				.hasSize(3)
				.map(McpTestRequestRecordingServletFilter.Call::headers)
				.allSatisfy(headers -> assertThat(headers).containsEntry("mcp-protocol-version",
						ProtocolVersions.MCP_2025_11_25));

			assertThat(response).isNotNull();
			assertThat(response.content()).hasSize(1)
				.first()
				.extracting(McpSchema.TextContent.class::cast)
				.extracting(McpSchema.TextContent::text)
				.isEqualTo(ProtocolVersions.MCP_2025_11_25);

			// Closing the session sends a DELETE, which must also carry the negotiated
			// version for the server to accept it.
			assertThat(client.closeGracefully()).isTrue();
			await().atMost(Duration.ofSeconds(5))
				.untilAsserted(
						() -> assertThat(requestRecordingFilter.getCalls()).filteredOn(c -> "DELETE".equals(c.method()))
							.singleElement()
							.extracting(McpTestRequestRecordingServletFilter.Call::headers)
							.satisfies(headers -> assertThat(headers).containsEntry("mcp-protocol-version",
									ProtocolVersions.MCP_2025_11_25)));
		}
	}

	@Test
	void clientDoesNotSupportProtocolVersion20241105ByDefault() {
		var transport = HttpClientStreamableHttpTransport.builder("http://localhost:" + PORT).build();

		// Testing it on the wire would require building a custom transport
		// We trust the protocolVersions() accessor instead
		assertThat(transport.protocolVersions()).containsExactly(ProtocolVersions.MCP_2025_03_26,
				ProtocolVersions.MCP_2025_06_18, ProtocolVersions.MCP_2025_11_25);
	}

	@Test
	void serverDoesNotSupportProtocolVersion20241105() {
		var clientTransport = HttpClientStreamableHttpTransport.builder("http://localhost:" + PORT)
			.supportedProtocolVersions(List.of(ProtocolVersions.MCP_2024_11_05))
			.build();
		try (var client = McpClient.sync(clientTransport).build()) {
			assertThatThrownBy(client::initialize).rootCause()
				.isInstanceOf(McpError.class)
				.asInstanceOf(type(McpError.class))
				.extracting(Throwable::getMessage)
				.isEqualTo("Unsupported protocol version");
			mcpServer.close();
		}

	}

}
