/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.modelcontextprotocol.json.McpJsonDefaults;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServerCardTests {

	private static final URI CATALOG = URI.create("https://example.com/.well-known/ai-catalog.json");

	private static final String CARD = "https://example.com/card";

	private static final String OTHER_CARD = "https://elsewhere.example/card";

	private static final Map<String, Object> EXTENSIONS = Map.of("io.example/feature", Map.of("enabled", true));

	private final HttpClient http = mock(HttpClient.class);

	private final Map<URI, List<Reply>> replies = new LinkedHashMap<>();

	private final List<HttpRequest> requests = new ArrayList<>();

	@BeforeEach
	void setup() throws Exception {
		when(this.http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
		doAnswer(invocation -> {
			HttpRequest request = invocation.getArgument(0);
			this.requests.add(request);
			var queue = this.replies.get(request.uri());
			assertThat(queue).as("responses for %s", request.uri()).isNotEmpty();
			return queue.remove(0).response();
		}).when(this.http).send(any(), any());
	}

	@Test
	void validatesAndSnapshotsCard() throws IOException {
		var remote = new LinkedHashMap<>(Map.of("type", "streamable-http", "url", "https://example.com/mcp"));
		Map<String, Object> source = new LinkedHashMap<>(card("https://example.com/mcp"));
		source.put("remotes", List.of(remote));
		ServerCard card = ServerCard.of(source);
		remote.put("type", "stdio");
		assertThat(card.document().get("remotes"))
			.isEqualTo(List.of(Map.of("type", "streamable-http", "url", "https://example.com/mcp")));
		assertThatIllegalArgumentException().isThrownBy(() -> ServerCard.of(source));
		source.put("remotes", List.of());
		source.put("packages", List.of());
		assertThatIllegalArgumentException().isThrownBy(() -> ServerCard.of(source));
		source.remove("packages");
		source.put("version", "1.x");
		assertThatIllegalArgumentException().isThrownBy(() -> ServerCard.of(source));
	}

	@Test
	void discoverySeparatesInlineCrossOriginAndSameOriginTrust() throws Exception {
		add(CATALOG,
				json(catalog(
						Map.of("identifier", "inline", "type", ServerCard.MEDIA_TYPE, "data",
								card("https://example.com/mcp")),
						Map.of("identifier", "external", "type", ServerCard.MEDIA_TYPE, "url", OTHER_CARD),
						Map.of("identifier", "hosted", "type", ServerCard.MEDIA_TYPE, "url", "/card"))));
		add(URI.create(OTHER_CARD), json(card("https://example.com/mcp")));
		add(URI.create(CARD), json(card("https://{host}/mcp")));

		var cards = new ServerCardDiscovery(this.http).discover(URI.create("https://example.com/mcp"));
		assertThat(cards).hasSize(3);
		assertThat(cards.get(0).trustedExtensionsInfo(0, Map.of())).isEmpty();
		assertThat(cards.get(1).trustedExtensionsInfo(0, Map.of())).isEmpty();
		assertThat(cards.get(2).trustedExtensionsInfo(0, Map.of("host", "example.com:443"))).isEqualTo(EXTENSIONS);
		assertThat(cards.get(2).trustedExtensionsInfo(0, Map.of("host", "example.com:444"))).isEmpty();
		assertThat(cards.get(2).trustedExtensionsInfo(0, Map.of())).isEmpty();
		assertThat(cards.get(2).advisoryDocument().toString()).doesNotContain("extensionsInfo");
		assertThat(this.requests).extracting(request -> request.headers().firstValue("Accept").orElseThrow())
			.containsExactly(ServerCardServlet.CATALOG_MEDIA_TYPE, ServerCard.MEDIA_TYPE, ServerCard.MEDIA_TYPE);
	}

	@Test
	void crossOriginRedirectCannotRegainTrustEvenWhenItReturnsToOriginalOrigin() throws Exception {
		URI original = URI.create(CARD);
		URI finalUrl = original.resolve("/final");
		add(original, redirect(OTHER_CARD));
		add(URI.create(OTHER_CARD), redirect(finalUrl.toString()));
		add(finalUrl, json(card("https://example.com/mcp")));
		assertThat(new ServerCardDiscovery(this.http).fetchCard(original).trustedExtensionsInfo(0, Map.of())).isEmpty();
	}

	@Test
	void sameOriginRedirectKeepsTrustButLoopbackHttpDoesNot() throws Exception {
		URI original = URI.create(CARD);
		URI finalUrl = original.resolve("/final");
		URI loopback = URI.create("http://localhost/card");
		add(original, redirect("/final"));
		add(finalUrl, json(card("https://example.com/mcp")));
		add(loopback, json(card("http://localhost/mcp")));
		var discovery = new ServerCardDiscovery(this.http);
		assertThat(discovery.fetchCard(original).trustedExtensionsInfo(0, Map.of())).isEqualTo(EXTENSIONS);
		assertThat(discovery.fetchCard(loopback).trustedExtensionsInfo(0, Map.of())).isEmpty();
	}

	@Test
	void rejectsCatalogEntryWithBothUrlAndData() throws Exception {
		add(CATALOG, json(catalog(Map.of("identifier", "ambiguous", "type", ServerCard.MEDIA_TYPE, "url", CARD, "data",
				card("https://example.com/mcp")))));
		assertThatIOException().isThrownBy(() -> new ServerCardDiscovery(this.http).discover(CATALOG))
			.withMessageContaining("exactly one");
		assertThat(this.requests).hasSize(1);
	}

	@Test
	void revalidatesStaleCardAndReusesFreshRepresentation() throws Exception {
		URI uri = URI.create(CARD);
		add(uri, new Reply(200, Map.of("ETag", List.of("\"tag\""), "Cache-Control", List.of("max-age=0")),
				json(card("https://example.com/mcp")).body()));
		add(uri, new Reply(304, Map.of("Cache-Control", List.of("max-age=300")), ""));
		var discovery = new ServerCardDiscovery(this.http);
		var initial = discovery.fetchCard(uri);
		assertThat(discovery.fetchCard(uri).advisoryDocument()).isEqualTo(initial.advisoryDocument());
		assertThat(discovery.fetchCard(uri).trustedExtensionsInfo(0, Map.of())).isEqualTo(EXTENSIONS);
		assertThat(this.requests).hasSize(2);
		assertThat(this.requests.get(1).headers().firstValue("If-None-Match")).contains("\"tag\"");
	}

	@Test
	void rejectsOversizedDiscoveryResponse() throws IOException {
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/card", exchange -> {
			try (exchange) {
				byte[] body = new byte[1024 * 1024 + 1];
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
			}
		});
		server.start();
		try {
			URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/card");
			assertThatIOException().isThrownBy(() -> new ServerCardDiscovery().fetchCard(url))
				.withMessageContaining("exceeds 1 MiB");
		}
		finally {
			server.stop(0);
		}
	}

	@Test
	void servletHonorsConditionalRequestsAndExposesTheValidator() throws Exception {
		var servlet = ServerCardServlet.card(ServerCard.of(card("https://example.com/mcp")));
		var request = mock(HttpServletRequest.class);
		when(request.getHeaders("If-None-Match")).thenReturn(Collections.emptyEnumeration());
		var headers = new LinkedHashMap<String, String>();
		var head = mock(HttpServletResponse.class);
		doAnswer(call -> headers.put(call.getArgument(0), call.getArgument(1))).when(head).setHeader(any(), any());
		servlet.doHead(request, head);
		assertThat(headers).containsEntry("Access-Control-Expose-Headers", "ETag").containsKey("ETag");
		verify(head).setContentType(ServerCard.MEDIA_TYPE);

		when(request.getHeaders("If-None-Match"))
			.thenReturn(Collections.enumeration(List.of("\"older\", W/" + headers.get("ETag"))));
		var conditional = mock(HttpServletResponse.class);
		servlet.doGet(request, conditional);
		verify(conditional).setStatus(304);
		verify(conditional).setHeader("ETag", headers.get("ETag"));
	}

	private void add(URI uri, Reply reply) {
		this.replies.computeIfAbsent(uri, key -> new ArrayList<>()).add(reply);
	}

	private static Map<String, Object> card(String remote) {
		return Map.of("$schema", ServerCard.SCHEMA, "name", "com.example/test", "version", "1.0.0", "description",
				"Test server", "remotes",
				List.of(Map.of("type", "streamable-http", "url", remote, "extensionsInfo", EXTENSIONS)));
	}

	@SafeVarargs
	private static Map<String, Object> catalog(Map<String, Object>... entries) {
		return Map.of("specVersion", "1.0", "entries", List.of(entries));
	}

	private static Reply json(Map<String, Object> document) throws IOException {
		return new Reply(200, Map.of(), McpJsonDefaults.getMapper().writeValueAsString(document));
	}

	private static Reply redirect(String location) {
		return new Reply(302, Map.of("Location", List.of(location)), "");
	}

	private record Reply(int status, Map<String, List<String>> headers, String body) {
		HttpResponse<?> response() {
			HttpResponse<?> response = mock(HttpResponse.class);
			when(response.statusCode()).thenReturn(this.status);
			when(response.headers()).thenReturn(HttpHeaders.of(this.headers, (name, value) -> true));
			doAnswer(call -> this.body.getBytes(StandardCharsets.UTF_8)).when(response).body();
			return response;
		}
	}

}
