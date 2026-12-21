/*
 * Copyright 2026 - 2026 the original author or authors.
 */

package io.modelcontextprotocol.spec;

import static io.modelcontextprotocol.util.McpJsonMapperUtils.JSON_MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.modelcontextprotocol.json.McpJsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Forward/backward compatibility tests for wire-serialized records:
 * <ul>
 * <li>Unknown fields are ignored (forward compat: old client, new server).</li>
 * <li>Optional fields absent from wire deserialize to {@code null} (backward
 * compat).</li>
 * <li>Null optional fields are omitted from serialized output ({@code NON_ABSENT}).</li>
 * </ul>
 */
class SchemaEvolutionTests {

	private final McpJsonMapper mapper = JSON_MAPPER;

	// -----------------------------------------------------------------------
	// TextContent
	// -----------------------------------------------------------------------

	@Test
	void textContentUnknownFieldsIgnored() throws IOException {
		String json = """
				{"type":"text","text":"hi","newFieldFromFutureVersion":"ignored","nested":{"a":1}}
				""";
		McpSchema.TextContent content = mapper.readValue(json, McpSchema.TextContent.class);
		assertThat(content.text()).isEqualTo("hi");
	}

	@Test
	void textContentNullAnnotationsOmitted() throws IOException {
		McpSchema.TextContent content = McpSchema.TextContent.builder("hello").build();
		String json = mapper.writeValueAsString(content);
		assertThat(json).doesNotContain("annotations");
	}

	// -----------------------------------------------------------------------
	// Prompt — null arguments must NOT coerce to empty list on the wire
	// -----------------------------------------------------------------------

	@Test
	void promptWithNullArgumentsDeserializesAsNull() throws IOException {
		String json = """
				{"name":"p","description":"desc"}
				""";
		McpSchema.Prompt prompt = mapper.readValue(json, McpSchema.Prompt.class);
		assertThat(prompt.arguments()).isNull();
	}

	@Test
	void promptWithNullArgumentsOmitsFieldOnWire() throws IOException {
		McpSchema.Prompt prompt = McpSchema.Prompt.builder("p").description("desc").build();
		String json = mapper.writeValueAsString(prompt);
		assertThat(json).doesNotContain("arguments");
	}

	@Test
	void promptUnknownFieldsIgnored() throws IOException {
		String json = """
				{"name":"p","description":"desc","futureField":true}
				""";
		McpSchema.Prompt prompt = mapper.readValue(json, McpSchema.Prompt.class);
		assertThat(prompt.name()).isEqualTo("p");
	}

	// -----------------------------------------------------------------------
	// InitializeRequest
	// -----------------------------------------------------------------------

	@Test
	void initializeRequestUnknownFieldsIgnored() throws IOException {
		String json = """
				{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"},
				 "unknownFuture":"value"}
				""";
		McpSchema.InitializeRequest req = mapper.readValue(json, McpSchema.InitializeRequest.class);
		assertThat(req.protocolVersion()).isEqualTo("2025-06-18");
	}

	// -----------------------------------------------------------------------
	// CompleteCompletion — NON_ABSENT (was ALWAYS)
	// -----------------------------------------------------------------------

	@Test
	void completeCompletionOmitsNullOptionals() throws IOException {
		McpSchema.CompleteResult.CompleteCompletion c = new McpSchema.CompleteResult.CompleteCompletion(List.of("x"));
		String json = mapper.writeValueAsString(c);
		assertThat(json).doesNotContain("total");
		assertThat(json).doesNotContain("hasMore");
	}

	@Test
	void completeCompletionUnknownFieldsIgnored() throws IOException {
		String json = """
				{"values":["a","b"],"newField":99}
				""";
		McpSchema.CompleteResult.CompleteCompletion c = mapper.readValue(json,
				McpSchema.CompleteResult.CompleteCompletion.class);
		assertThat(c.values()).containsExactly("a", "b");
	}

	// -----------------------------------------------------------------------
	// LoggingLevel — lenient deserialization via @JsonCreator
	// -----------------------------------------------------------------------

	@Test
	void loggingLevelDeserializesFromString() throws IOException {
		String json = "\"warning\"";
		McpSchema.LoggingLevel level = mapper.readValue(json, McpSchema.LoggingLevel.class);
		assertThat(level).isEqualTo(McpSchema.LoggingLevel.WARNING);
	}

	@Test
	void loggingLevelUnknownValueReturnsNull() throws IOException {
		String json = "\"nonexistent\"";
		McpSchema.LoggingLevel level = mapper.readValue(json, McpSchema.LoggingLevel.class);
		assertThat(level).isNull();
	}

	@Test
	void loggingLevelDeserializationIgnoresTheDefaultLocale() throws IOException {
		Locale defaultLocale = Locale.getDefault();
		// Under a Turkish locale, "INFO".toLowerCase() yields a dotless "ınfo"
		Locale.setDefault(Locale.forLanguageTag("tr-TR"));
		try {
			for (McpSchema.LoggingLevel expected : McpSchema.LoggingLevel.values()) {
				String json = "\"" + expected.name() + "\"";
				assertThat(mapper.readValue(json, McpSchema.LoggingLevel.class)).isEqualTo(expected);
			}
		}
		finally {
			Locale.setDefault(defaultLocale);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "{}", "{\"level\":\"verbose\"}" })
	void setLevelRequestWithoutValidLevelFailsInsteadOfDefaulting(String json) {
		assertThatThrownBy(() -> mapper.readValue(json, McpSchema.SetLevelRequest.class))
			.isInstanceOf(IOException.class);
	}

	@Test
	void setLevelRequestRejectsNullLevel() {
		assertThatThrownBy(() -> new McpSchema.SetLevelRequest(null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void setLevelRequestUnknownFieldsIgnored() throws IOException {
		String json = """
				{"level":"error","futureField":1}
				""";
		McpSchema.SetLevelRequest request = mapper.readValue(json, McpSchema.SetLevelRequest.class);
		assertThat(request.level()).isEqualTo(McpSchema.LoggingLevel.ERROR);
	}

	// -----------------------------------------------------------------------
	// ServerCapabilities nested records — unknown fields
	// -----------------------------------------------------------------------

	@Test
	void serverCapabilitiesUnknownFieldsIgnored() throws IOException {
		String json = """
				{"tools":{"listChanged":true,"futureField":"x"},"unknownCap":{}}
				""";
		McpSchema.ServerCapabilities caps = mapper.readValue(json, McpSchema.ServerCapabilities.class);
		assertThat(caps.tools()).isNotNull();
		assertThat(caps.tools().listChanged()).isTrue();
	}

	@Test
	void serverCapabilitiesWithoutExtensionsDeserializesAsNull() throws IOException {
		String json = """
				{"tools":{"listChanged":true}}
				""";
		McpSchema.ServerCapabilities caps = mapper.readValue(json, McpSchema.ServerCapabilities.class);
		assertThat(caps.extensions()).isNull();
	}

	@Test
	void serverCapabilitiesWithNullExtensionsOmitsFieldOnWire() throws IOException {
		String json = mapper.writeValueAsString(McpSchema.ServerCapabilities.builder().tools(true).build());
		assertThat(json).doesNotContain("extensions");
	}

	@Test
	void serverCapabilitiesExtensionsRoundTrip() throws IOException {
		Map<String, Map<String, Object>> extensions = Map.of("com.example/ext-with-settings", Map.of("maxDepth", 3),
				"com.example/ext-without-settings", Map.of());
		McpSchema.ServerCapabilities caps = McpSchema.ServerCapabilities.builder().extensions(extensions).build();

		String json = mapper.writeValueAsString(caps);
		assertThat(json).contains("\"com.example/ext-without-settings\":{}");

		McpSchema.ServerCapabilities parsed = mapper.readValue(json, McpSchema.ServerCapabilities.class);
		assertThat(parsed.extensions()).isEqualTo(extensions);
	}

	// -----------------------------------------------------------------------
	// ClientCapabilities.extensions
	// -----------------------------------------------------------------------

	@Test
	void clientCapabilitiesWithoutExtensionsDeserializesAsNull() throws IOException {
		String json = """
				{"roots":{"listChanged":true},"sampling":{}}
				""";
		McpSchema.ClientCapabilities caps = mapper.readValue(json, McpSchema.ClientCapabilities.class);
		assertThat(caps.extensions()).isNull();
	}

	@Test
	void clientCapabilitiesWithNullExtensionsOmitsFieldOnWire() throws IOException {
		String json = mapper.writeValueAsString(McpSchema.ClientCapabilities.builder().sampling().build());
		assertThat(json).doesNotContain("extensions");
	}

	@Test
	void clientCapabilitiesWithExtensionsUnknownFieldsIgnored() throws IOException {
		String json = """
				{"extensions":{"io.modelcontextprotocol/tasks":{}},"futureCapability":{"a":1}}
				""";
		McpSchema.ClientCapabilities caps = mapper.readValue(json, McpSchema.ClientCapabilities.class);
		assertThat(caps.extensions()).containsOnlyKeys("io.modelcontextprotocol/tasks");
	}

	@Test
	void clientCapabilitiesExtensionsRoundTrip() throws IOException {
		Map<String, Map<String, Object>> extensions = Map.of("com.example/ext-with-settings", Map.of("maxDepth", 3),
				"com.example/ext-without-settings", Map.of());
		McpSchema.ClientCapabilities caps = McpSchema.ClientCapabilities.builder().extensions(extensions).build();

		String json = mapper.writeValueAsString(caps);
		assertThat(json).contains("\"com.example/ext-without-settings\":{}");

		McpSchema.ClientCapabilities parsed = mapper.readValue(json, McpSchema.ClientCapabilities.class);
		assertThat(parsed.extensions()).isEqualTo(extensions);
	}

	// -----------------------------------------------------------------------
	// JSONRPCError
	// -----------------------------------------------------------------------

	@Test
	void jsonRpcErrorUnknownFieldsIgnored() throws IOException {
		String json = """
				{"code":-32601,"message":"Not found","futureData":{"detail":"x"}}
				""";
		McpSchema.JSONRPCResponse.JSONRPCError error = mapper.readValue(json,
				McpSchema.JSONRPCResponse.JSONRPCError.class);
		assertThat(error.code()).isEqualTo(-32601);
		assertThat(error.message()).isEqualTo("Not found");
	}

}
