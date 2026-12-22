/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;

/**
 * Experimental blocking HTTP discovery for SEP-2127. Discovery does not open an MCP
 * session or configure the MCP client. Use only where outgoing requests to URLs
 * advertised in catalogs and redirects are permitted by your application.
 */
public final class ServerCardDiscovery {

	private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

	private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");

	private static final long MAX_DOCUMENT_BYTES = 1024 * 1024;

	private static final Pattern VARIABLE = Pattern.compile("\\{([a-zA-Z_][a-zA-Z0-9_]*)}");

	private final HttpClient client;

	private final McpJsonMapper mapper = McpJsonDefaults.getMapper();

	private final Map<URI, CachedResponse> cache = new LinkedHashMap<>();

	public ServerCardDiscovery() {
		this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
	}

	/**
	 * Use an HTTP client without automatic redirects, cookies, or an authenticator.
	 * Redirects are handled here to retain evidence of every origin transition.
	 * @param client the transport for public discovery requests
	 */
	public ServerCardDiscovery(HttpClient client) {
		if (client.followRedirects() != HttpClient.Redirect.NEVER || client.authenticator().isPresent()
				|| client.cookieHandler().isPresent()) {
			throw new IllegalArgumentException("Discovery requires an HTTP client without redirects or credentials");
		}
		this.client = client;
	}

	/**
	 * Find cards in the origin's well-known AI Catalog, in catalog order.
	 * @param origin a URI on the origin to discover; its path is ignored
	 * @return the discovered cards, with per-remote trust checks
	 * @throws IOException if a document cannot be retrieved or is invalid
	 * @throws InterruptedException if an HTTP request is interrupted
	 */
	public List<DiscoveredCard> discover(URI origin) throws IOException, InterruptedException {
		requireFetchUri(origin);
		var catalog = fetch(origin.resolve(ServerCardServlet.CATALOG_PATH), ServerCardServlet.CATALOG_MEDIA_TYPE);
		var document = this.mapper.readValue(catalog.body(), ServerCard.JSON_OBJECT);
		if (document == null || !(document.get("specVersion") instanceof String version) || version.isBlank()
				|| !(document.get("entries") instanceof List<?> entries)) {
			throw new IOException("Invalid AI Catalog: expected specVersion and entries");
		}
		List<DiscoveredCard> cards = new ArrayList<>();
		for (Object item : entries) {
			if (!(item instanceof Map<?, ?> entry)) {
				throw new IOException("Invalid AI Catalog: entries must be objects");
			}
			if (!ServerCard.MEDIA_TYPE.equals(entry.get("type"))) {
				continue;
			}
			if (!(entry.get("identifier") instanceof String identifier) || identifier.isBlank()
					|| entry.containsKey("url") == entry.containsKey("data")) {
				throw new IOException(
						"Invalid AI Catalog Server Card entry: expected identifier and exactly one of url/data");
			}
			if (entry.get("url") instanceof String url) {
				URI hosted;
				try {
					hosted = catalog.uri().resolve(URI.create(url));
					requireFetchUri(hosted);
				}
				catch (IllegalArgumentException ex) {
					throw new IOException("Invalid AI Catalog Server Card URL", ex);
				}
				cards.add(fetchCard(hosted));
			}
			else if (entry.get("data") instanceof Map<?, ?> data) {
				cards.add(new DiscoveredCard(validate(ServerCard.freezeObject(data)), null));
			}
			else {
				throw new IOException("Invalid AI Catalog Server Card entry: expected URL string or inline object");
			}
		}
		return List.copyOf(cards);
	}

	/**
	 * Fetch an explicitly known hosted card. No Server Card URL is guessed.
	 * @param url the hosted card URL
	 * @return the card and its provenance
	 * @throws IOException if the card cannot be retrieved or is invalid
	 * @throws InterruptedException if the HTTP request is interrupted
	 */
	public DiscoveredCard fetchCard(URI url) throws IOException, InterruptedException {
		var fetched = fetch(url, ServerCard.MEDIA_TYPE);
		return new DiscoveredCard(validate(this.mapper.readValue(fetched.body(), ServerCard.JSON_OBJECT)),
				fetched.sameOrigin() && "https".equalsIgnoreCase(fetched.uri().getScheme()) ? fetched.uri() : null);
	}

	private ServerCard validate(Map<String, Object> document) throws IOException {
		try {
			return ServerCard.of(document, this.mapper);
		}
		catch (IllegalArgumentException ex) {
			throw new IOException("Invalid Server Card", ex);
		}
	}

	private FetchResult fetch(URI url, String accept) throws IOException, InterruptedException {
		requireFetchUri(url);
		boolean sameOrigin = true;
		for (int redirects = 0; redirects <= 3; redirects++) {
			CachedResponse cached;
			synchronized (this.cache) {
				cached = this.cache.get(url);
			}
			if (cached != null && cached.accept().equals(accept) && Instant.now().isBefore(cached.expires())) {
				return new FetchResult(url, sameOrigin, cached.body());
			}
			HttpRequest.Builder request = HttpRequest.newBuilder(url)
				.timeout(Duration.ofSeconds(15))
				.header("Accept", accept);
			boolean revalidate = cached != null && cached.accept().equals(accept) && cached.etag() != null;
			if (revalidate) {
				request.header("If-None-Match", cached.etag());
			}
			HttpResponse<byte[]> response = this.client.send(request.GET().build(), info -> info.statusCode() == 200
					? boundedBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
			int status = response.statusCode();
			if (REDIRECTS.contains(status)) {
				discard(url);
				URI next;
				try {
					String location = response.headers()
						.firstValue("Location")
						.orElseThrow(() -> new IOException("Discovery redirect has no Location"));
					next = url.resolve(location);
					requireFetchUri(next);
				}
				catch (IllegalArgumentException ex) {
					throw new IOException("Invalid discovery redirect", ex);
				}
				sameOrigin &= sameOrigin(url, next);
				url = next;
				continue;
			}
			if (status == 304 && revalidate) {
				remember(url, accept, response.headers(), cached.body(), cached);
				return new FetchResult(url, sameOrigin, cached.body());
			}
			if (status != 200) {
				discard(url);
				throw new IOException("Discovery request returned HTTP " + status + " for " + url);
			}
			remember(url, accept, response.headers(), response.body(), null);
			return new FetchResult(url, sameOrigin, response.body());
		}
		throw new IOException("Too many discovery redirects");
	}

	private static HttpResponse.BodySubscriber<byte[]> boundedBody() {
		var delegate = HttpResponse.BodySubscribers.ofByteArray();
		return new HttpResponse.BodySubscriber<>() {
			private Flow.Subscription subscription;

			private long remaining = MAX_DOCUMENT_BYTES;

			@Override
			public CompletionStage<byte[]> getBody() {
				return delegate.getBody();
			}

			@Override
			public void onSubscribe(Flow.Subscription subscription) {
				this.subscription = subscription;
				delegate.onSubscribe(subscription);
			}

			@Override
			public void onNext(List<ByteBuffer> buffers) {
				this.remaining -= buffers.stream().mapToLong(ByteBuffer::remaining).sum();
				if (this.remaining < 0) {
					this.subscription.cancel();
					delegate.onError(new IOException("Discovery document exceeds 1 MiB"));
				}
				else {
					delegate.onNext(buffers);
				}
			}

			@Override
			public void onError(Throwable error) {
				delegate.onError(error);
			}

			@Override
			public void onComplete() {
				delegate.onComplete();
			}
		};
	}

	private void remember(URI url, String accept, HttpHeaders headers, byte[] body, CachedResponse previous) {
		List<String> controls = headers.allValues("Cache-Control");
		String control = controls.isEmpty() && previous != null ? previous.control() : String.join(",", controls);
		List<String> directives = Arrays.stream(control.split(",")).map(String::strip).toList();
		String etag = headers.firstValue("ETag").orElse(previous == null ? null : previous.etag());
		long maxAge = age(directives, "max-age");
		long age = age(List.of("age=" + headers.firstValue("Age").orElse("0")), "age");
		synchronized (this.cache) {
			boolean variesOnEverything = headers.allValues("Vary")
				.stream()
				.flatMap(value -> Arrays.stream(value.split(",")))
				.anyMatch(value -> "*".equals(value.strip()));
			if (variesOnEverything || hasDirective(directives, "no-store") || (etag == null && maxAge == 0)) {
				this.cache.remove(url);
				return;
			}
			long freshness = hasDirective(directives, "no-cache") ? 0 : Math.max(0, maxAge - age);
			this.cache.put(url, new CachedResponse(accept, etag, control, Instant.now().plusSeconds(freshness), body));
			if (this.cache.size() > 64) {
				this.cache.remove(this.cache.keySet().iterator().next());
			}
		}
	}

	private void discard(URI url) {
		synchronized (this.cache) {
			this.cache.remove(url);
		}
	}

	private static boolean hasDirective(List<String> directives, String name) {
		return directives.stream().anyMatch(value -> name.equalsIgnoreCase(value.split("=", 2)[0].strip()));
	}

	private static long age(List<String> directives, String name) {
		for (String directive : directives) {
			String[] pair = directive.split("=", 2);
			if (pair.length == 2 && name.equalsIgnoreCase(pair[0].strip())) {
				String seconds = pair[1].strip();
				if (seconds.startsWith("\"") && seconds.endsWith("\"") && seconds.length() >= 2) {
					seconds = seconds.substring(1, seconds.length() - 1);
				}
				if (seconds.matches("[0-9]{1,10}")) {
					return Long.parseLong(seconds);
				}
			}
		}
		return 0;
	}

	static void requireHttpUri(URI uri) {
		if (uri == null || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
				|| !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
			throw new IllegalArgumentException("Expected an absolute HTTP(S) URL without user info or fragment");
		}
	}

	private static void requireFetchUri(URI uri) {
		requireHttpUri(uri);
		if ("http".equalsIgnoreCase(uri.getScheme()) && LOOPBACK.stream().noneMatch(uri.getHost()::equalsIgnoreCase)) {
			throw new IllegalArgumentException("Discovery requires HTTPS except on loopback");
		}
	}

	private static boolean sameOrigin(URI first, URI second) {
		return first.getScheme().equalsIgnoreCase(second.getScheme())
				&& first.getHost().equalsIgnoreCase(second.getHost()) && port(first) == port(second);
	}

	private static int port(URI uri) {
		return uri.getPort() == -1 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
	}

	private record CachedResponse(String accept, String etag, String control, Instant expires, byte[] body) {
	}

	private record FetchResult(URI uri, boolean sameOrigin, byte[] body) {
	}

	/**
	 * A card discovered via HTTP. Extension information is only exposed by
	 * {@link #trustedExtensionsInfo(int, Map)}.
	 */
	public static final class DiscoveredCard {

		private final Map<String, Object> advisoryDocument;

		private final List<?> remotes;

		private final URI trustedOrigin;

		private DiscoveredCard(ServerCard card, URI trustedOrigin) {
			this.trustedOrigin = trustedOrigin;
			Map<String, Object> advisory = new LinkedHashMap<>(card.document());
			this.remotes = advisory.get("remotes") instanceof List<?> list ? list : List.of();
			if (advisory.containsKey("remotes")) {
				List<Map<String, Object>> sanitized = new ArrayList<>();
				for (Object value : this.remotes) {
					Map<String, Object> remote = new LinkedHashMap<>(ServerCard.freezeObject((Map<?, ?>) value));
					remote.remove("extensionsInfo");
					sanitized.add(remote);
				}
				advisory.put("remotes", sanitized);
			}
			this.advisoryDocument = ServerCard.freezeObject(advisory);
		}

		/**
		 * Return the advisory card with per-remote extension information removed.
		 * @return the immutable advisory document
		 */
		public Map<String, Object> advisoryDocument() {
			return this.advisoryDocument;
		}

		/**
		 * Return extension information only when this card was fetched over HTTPS with no
		 * cross-origin redirect and the selected remote resolves to the same origin. Use
		 * the same URL-template values as the live connection. This metadata does not
		 * establish support for an extension.
		 * @param remoteIndex index in the advisory document's remotes array
		 * @param variables values for variables in that remote's URL template
		 * @return immutable extension information, or an empty map if unavailable or
		 * untrusted
		 */
		public Map<String, Object> trustedExtensionsInfo(int remoteIndex, Map<String, String> variables) {
			Map<?, ?> remote = (Map<?, ?>) this.remotes.get(remoteIndex);
			if (this.trustedOrigin == null || !(remote.get("extensionsInfo") instanceof Map<?, ?> info)) {
				return Map.of();
			}
			String template = (String) remote.get("url");
			Matcher matcher = VARIABLE.matcher(template);
			StringBuilder resolved = new StringBuilder();
			while (matcher.find()) {
				String value = variables.get(matcher.group(1));
				if (value == null) {
					return Map.of();
				}
				matcher.appendReplacement(resolved, Matcher.quoteReplacement(value));
			}
			matcher.appendTail(resolved);
			try {
				URI uri = URI.create(resolved.toString());
				requireHttpUri(uri);
				return sameOrigin(this.trustedOrigin, uri) ? ServerCard.freezeObject(info) : Map.of();
			}
			catch (IllegalArgumentException ex) {
				return Map.of();
			}
		}

	}

}
