/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.modelcontextprotocol.json.McpJsonDefaults;

/**
 * Experimental opt-in HTTP endpoints for public, static discovery documents. Register the
 * card as a separate servlet alongside the MCP transport, normally at
 * {@code <mcp-endpoint>/server-card}. Mount the catalog at the origin root.
 */
public final class ServerCardServlet extends HttpServlet {

	public static final String CATALOG_PATH = "/.well-known/ai-catalog.json";

	public static final String CATALOG_MEDIA_TYPE = "application/ai-catalog+json";

	private static final Pattern ENTITY_TAG = Pattern.compile("(?:^|,)\\s*((?:W/)?\"[^\"]*\"|\\*)\\s*(?=,|$)");

	private final String mediaType;

	private final byte[] body;

	private final String etag;

	private ServerCardServlet(String mediaType, Map<String, ?> document) throws IOException {
		this.mediaType = mediaType;
		this.body = McpJsonDefaults.getMapper().writeValueAsBytes(document);
		try {
			this.etag = "\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(this.body)) + "\"";
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is required by the Java platform", ex);
		}
	}

	/**
	 * Create a servlet serving one validated card.
	 * @param card the public card
	 * @return the card servlet
	 * @throws IOException if the card cannot be serialized
	 */
	public static ServerCardServlet card(ServerCard card) throws IOException {
		return new ServerCardServlet(ServerCard.MEDIA_TYPE, card.document());
	}

	/**
	 * Create a single-entry catalog referencing a hosted card. An absolute URL is
	 * explicit so that discovery does not depend on untrusted Host headers.
	 * @param identifier the logical AI Catalog identifier
	 * @param cardUrl the public card URL
	 * @return the catalog servlet
	 * @throws IOException if the catalog cannot be serialized
	 */
	public static ServerCardServlet catalog(String identifier, URI cardUrl) throws IOException {
		if (identifier == null || identifier.isBlank()) {
			throw new IllegalArgumentException("A catalog identifier is required");
		}
		ServerCardDiscovery.requireHttpUri(cardUrl);
		return new ServerCardServlet(CATALOG_MEDIA_TYPE, Map.of("specVersion", "1.0", "entries",
				List.of(Map.of("identifier", identifier, "type", ServerCard.MEDIA_TYPE, "url", cardUrl.toString()))));
	}

	@Override
	protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
		serve(request, response, true);
	}

	@Override
	protected void doHead(HttpServletRequest request, HttpServletResponse response) throws IOException {
		serve(request, response, false);
	}

	@Override
	protected void doOptions(HttpServletRequest request, HttpServletResponse response) {
		cors(response);
		response.setHeader("Allow", "GET, HEAD, OPTIONS");
		response.setStatus(HttpServletResponse.SC_NO_CONTENT);
	}

	private void serve(HttpServletRequest request, HttpServletResponse response, boolean writeBody) throws IOException {
		cors(response);
		response.setHeader("Cache-Control", "public, max-age=3600");
		response.setHeader("ETag", this.etag);
		var values = request.getHeaders("If-None-Match");
		while (values != null && values.hasMoreElements()) {
			var tags = ENTITY_TAG.matcher(values.nextElement());
			while (tags.find()) {
				String tag = tags.group(1);
				if ("*".equals(tag) || this.etag.equals(tag) || ("W/" + this.etag).equals(tag)) {
					response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
					return;
				}
			}
		}
		response.setContentType(this.mediaType);
		response.setContentLength(this.body.length);
		if (writeBody) {
			response.getOutputStream().write(this.body);
		}
	}

	private static void cors(HttpServletResponse response) {
		response.setHeader("Access-Control-Allow-Origin", "*");
		response.setHeader("Access-Control-Allow-Methods", "GET");
		response.setHeader("Access-Control-Allow-Headers", "Content-Type, If-None-Match");
		response.setHeader("Access-Control-Expose-Headers", "ETag");
	}

}
