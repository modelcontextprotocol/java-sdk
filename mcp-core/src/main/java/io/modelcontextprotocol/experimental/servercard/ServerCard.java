/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;

/**
 * An experimental SEP-2127 Server Card. The document is validated against the bundled v1
 * schema and preserves extension fields. A card describes remote connectivity only; live
 * MCP discovery and negotiation remain authoritative.
 */
public final class ServerCard {

	public static final String SCHEMA = "https://static.modelcontextprotocol.io/schemas/v1/server-card.schema.json";

	public static final String MEDIA_TYPE = "application/mcp-server-card+json";

	static final TypeRef<Map<String, Object>> JSON_OBJECT = new TypeRef<>() {
	};

	private static final Pattern VERSION_RANGE = Pattern.compile("^\\s*[~^<>=]|\\|\\||\\S\\s+-\\s+\\S");

	private static final Pattern VERSION_WILDCARD = Pattern.compile("(?:^|\\.)(?:[xX*])(?:\\.|$)");

	private final Map<String, Object> document;

	private ServerCard(Map<String, Object> document) {
		this.document = document;
	}

	/**
	 * Validate and snapshot a wire-format card. Use {@link #SCHEMA} for its
	 * {@code $schema} field.
	 * @param document the JSON-compatible fields of the card
	 * @return the validated card
	 * @throws IllegalArgumentException if the document is not a valid Server Card
	 * @throws IOException if the local schema cannot be read
	 */
	public static ServerCard of(Map<String, ?> document) throws IOException {
		return of(document, McpJsonDefaults.getMapper());
	}

	static ServerCard of(Map<String, ?> document, McpJsonMapper mapper) throws IOException {
		Map<String, Object> snapshot = freezeObject(document);
		var validation = McpJsonDefaults.getSchemaValidator().validate(loadSchema(mapper), snapshot);
		if (!validation.valid()) {
			throw new IllegalArgumentException("Invalid Server Card: " + validation.errorMessage());
		}
		if (snapshot.containsKey("packages")) {
			throw new IllegalArgumentException("A Server Card cannot advertise local packages");
		}
		String version = (String) snapshot.get("version");
		if (version.isBlank() || VERSION_RANGE.matcher(version).find()
				|| VERSION_WILDCARD.matcher(version.split("[-+]", 2)[0]).find()) {
			throw new IllegalArgumentException("A Server Card requires an exact version, not a range");
		}
		return new ServerCard(snapshot);
	}

	/**
	 * Return the immutable card document. Do not use documents from unknown sources for
	 * security decisions; use {@link ServerCardDiscovery} to track the provenance of HTTP
	 * discovery results.
	 * @return the card's wire-format fields
	 */
	public Map<String, Object> document() {
		return this.document;
	}

	private static Map<String, Object> loadSchema(McpJsonMapper mapper) throws IOException {
		try (InputStream schema = ServerCard.class.getResourceAsStream("server-card.schema.json")) {
			if (schema == null) {
				throw new IOException("Bundled Server Card schema is missing");
			}
			return mapper.readValue(schema.readAllBytes(), JSON_OBJECT);
		}
	}

	static Map<String, Object> freezeObject(Map<?, ?> object) {
		if (object == null) {
			throw new IllegalArgumentException("Expected a JSON object");
		}
		Map<String, Object> result = new LinkedHashMap<>();
		object.forEach((key, value) -> {
			if (!(key instanceof String name)) {
				throw new IllegalArgumentException("JSON object keys must be strings");
			}
			result.put(name, freeze(value));
		});
		return Collections.unmodifiableMap(result);
	}

	private static Object freeze(Object value) {
		if (value instanceof Map<?, ?> map) {
			return freezeObject(map);
		}
		if (value instanceof List<?> list) {
			List<Object> result = new ArrayList<>(list.size());
			list.forEach(item -> result.add(freeze(item)));
			return Collections.unmodifiableList(result);
		}
		if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) {
			return value;
		}
		throw new IllegalArgumentException("Expected a JSON value");
	}

}
