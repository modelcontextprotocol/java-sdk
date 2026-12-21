/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.server;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import io.modelcontextprotocol.MockMcpServerTransport;
import io.modelcontextprotocol.MockMcpServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the server side of {@code logging/setLevel}.
 *
 * <p>
 * The specification (2025-11-25, server/utilities/logging, "Error Handling") says that
 * servers SHOULD return the standard JSON-RPC error {@code -32602} (Invalid params) for
 * an invalid log level. The server must not repair the level to a default.
 */
class McpServerSetLevelTests {

	private MockMcpServerTransport serverTransport;

	private MockMcpServerTransportProvider transportProvider;

	private McpAsyncServer server;

	@BeforeEach
	void setUp() {
		this.serverTransport = new MockMcpServerTransport();
		this.transportProvider = new MockMcpServerTransportProvider(this.serverTransport);
		this.server = McpServer.async(this.transportProvider)
			.serverInfo(McpSchema.Implementation.builder("test-server", "1.0.0").build())
			.capabilities(McpSchema.ServerCapabilities.builder().logging().build())
			.build();

		this.transportProvider.simulateIncomingMessage(new McpSchema.JSONRPCRequest(McpSchema.METHOD_INITIALIZE, "init",
				McpSchema.InitializeRequest
					.builder(ProtocolVersions.MCP_2025_11_25, McpSchema.ClientCapabilities.builder().build(),
							McpSchema.Implementation.builder("test-client", "1.0.0").build())
					.build()));
		this.transportProvider.simulateIncomingMessage(
				new McpSchema.JSONRPCNotification(McpSchema.METHOD_NOTIFICATION_INITIALIZED, null));
		this.serverTransport.clearSentMessages();
	}

	@AfterEach
	void tearDown() {
		this.server.closeGracefully().subscribe();
	}

	private McpSchema.JSONRPCResponse setLevel(Map<String, Object> params) {
		this.transportProvider.simulateIncomingMessage(
				new McpSchema.JSONRPCRequest(McpSchema.METHOD_LOGGING_SET_LEVEL, "set-level", params));
		assertThat(this.serverTransport.getLastSentMessage()).isInstanceOf(McpSchema.JSONRPCResponse.class);
		return (McpSchema.JSONRPCResponse) this.serverTransport.getLastSentMessage();
	}

	@ParameterizedTest
	@EnumSource(McpSchema.LoggingLevel.class)
	void validLevelIsAcceptedWithEmptyResult(McpSchema.LoggingLevel level) {
		McpSchema.JSONRPCResponse response = setLevel(Map.of("level", level.name().toLowerCase(Locale.ROOT)));

		assertThat(response.error()).isNull();
		assertThat(response.result()).isEqualTo(Map.of());
	}

	@ParameterizedTest
	@MethodSource("invalidParams")
	void invalidLevelIsRejectedWithInvalidParams(Map<String, Object> params) {
		McpSchema.JSONRPCResponse response = setLevel(params);

		assertThat(response.result()).isNull();
		assertThat(response.error()).isNotNull();
		assertThat(response.error().code()).isEqualTo(McpSchema.ErrorCodes.INVALID_PARAMS);
	}

	static Stream<Map<String, Object>> invalidParams() {
		return Stream.of(Map.of("level", "verbose"), Map.of("level", ""), Map.of("level", 1),
				Collections.singletonMap("level", null), Map.of(), null);
	}

	@ParameterizedTest
	@MethodSource("invalidParams")
	void invalidLevelKeepsTheCurrentLevel(Map<String, Object> params) {
		setLevel(Map.of("level", "debug"));
		assertThat(this.transportProvider.getSession().isNotificationForLevelAllowed(McpSchema.LoggingLevel.DEBUG))
			.isTrue();

		setLevel(params);

		assertThat(this.transportProvider.getSession().isNotificationForLevelAllowed(McpSchema.LoggingLevel.DEBUG))
			.isTrue();
	}

}
