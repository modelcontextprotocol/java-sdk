/*
 * Copyright 2024-2026 the original author or authors.
 */

package io.modelcontextprotocol.client.transport;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.transport.customizer.DelegatingMcpAsyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.client.transport.customizer.McpAsyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.client.transport.customizer.McpHttpClientAuthorizationErrorHandler;
import io.modelcontextprotocol.client.transport.customizer.McpHttpClientTransportAuthorizationErrorHandler;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.ClosedMcpTransportSession;
import io.modelcontextprotocol.spec.DefaultMcpTransportSession;
import io.modelcontextprotocol.spec.DefaultMcpTransportStream;
import io.modelcontextprotocol.spec.HttpHeaders;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportException;
import io.modelcontextprotocol.spec.McpTransportSession;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import io.modelcontextprotocol.spec.McpTransportStream;
import io.modelcontextprotocol.spec.ProtocolVersions;
import io.modelcontextprotocol.util.Assert;
import io.modelcontextprotocol.util.Utils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;
import reactor.util.retry.Retry;

/**
 * An implementation of the Streamable HTTP protocol as defined by the
 * <code>2025-03-26</code> version of the MCP specification.
 *
 * <p>
 * The transport is capable of resumability and reconnects. It reacts to transport-level
 * session invalidation and will propagate {@link McpTransportSessionNotFoundException
 * appropriate exceptions} to the higher level abstraction layer when needed in order to
 * allow proper state management. The implementation handles servers that are stateful and
 * provide session meta information, but can also communicate with stateless servers that
 * do not provide a session identifier and do not support SSE streams.
 * </p>
 * <p>
 * This implementation does not handle backwards compatibility with the <a href=
 * "https://modelcontextprotocol.io/specification/2024-11-05/basic/transports#http-with-sse">"HTTP
 * with SSE" transport</a>. In order to communicate over the phased-out
 * <code>2024-11-05</code> protocol, use {@link HttpClientSseClientTransport} or
 * {@code WebFluxSseClientTransport}.
 * </p>
 *
 * @author Christian Tzolov
 * @author Daniel Garnier-Moiroux
 * @see <a href=
 * "https://modelcontextprotocol.io/specification/2025-03-26/basic/transports#streamable-http">Streamable
 * HTTP transport specification</a>
 */
public class HttpClientStreamableHttpTransport implements McpClientTransport {

	private static final Logger logger = LoggerFactory.getLogger(HttpClientStreamableHttpTransport.class);

	private static final String DEFAULT_ENDPOINT = "/mcp";

	/**
	 * Default maximum number of bytes read for a single inbound message.
	 */
	private static final int DEFAULT_MAX_RESPONSE_SIZE = 16 * 1024 * 1024; // 16MiB

	/**
	 * HTTP client for sending messages to the server. Uses HTTP POST over the message
	 * endpoint
	 */
	private final HttpClient httpClient;

	/** HTTP request builder for building requests to send messages to the server */
	private final HttpRequest.Builder requestBuilder;

	/**
	 * Event type for JSON-RPC messages received through the SSE connection. The server
	 * sends messages with this event type to transmit JSON-RPC protocol data.
	 */
	private static final String MESSAGE_EVENT_TYPE = "message";

	private static final String APPLICATION_JSON = "application/json";

	private static final String APPLICATION_JSON_UTF8 = "application/json; charset=utf-8";

	private static final String TEXT_EVENT_STREAM = "text/event-stream";

	public static int NOT_FOUND = 404;

	public static int METHOD_NOT_ALLOWED = 405;

	public static int BAD_REQUEST = 400;

	/**
	 * Determines whether an SSE event should be treated as a "message" event carrying a
	 * JSON-RPC payload.
	 *
	 * <p>
	 * Per the <a href=
	 * "https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation">
	 * SSE specification (WHATWG HTML Living Standard §9.2.6)</a>, an event with no
	 * explicit {@code event:} field MUST be dispatched as a {@code message} event by
	 * default. This method applies that rule by treating {@code null} or empty event
	 * names as equivalent to {@link #MESSAGE_EVENT_TYPE}.
	 *
	 * <p>
	 * This alignment ensures interoperability with MCP servers that emit bare
	 * {@code data:} frames without an accompanying {@code event:} line, which are valid
	 * per the SSE spec.
	 * @param eventName the SSE event name, which may be {@code null} or empty
	 * @return {@code true} if the event should be parsed as a JSON-RPC message
	 */
	static boolean isMessageEvent(String eventName) {
		return eventName == null || eventName.isEmpty() || MESSAGE_EVENT_TYPE.equals(eventName);
	}

	private final McpJsonMapper jsonMapper;

	private final URI baseUri;

	private final String endpoint;

	private final boolean openConnectionOnStartup;

	private final McpHttpClientTransportAuthorizationErrorHandler authorizationErrorHandler;

	private final boolean resumableStreams;

	private final McpAsyncHttpClientRequestCustomizer httpRequestCustomizer;

	private final AtomicReference<McpTransportSession<Disposable>> activeSession = new AtomicReference<>();

	private final AtomicReference<Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>> handler = new AtomicReference<>();

	private final AtomicReference<Consumer<Throwable>> exceptionHandler = new AtomicReference<>();

	/**
	 * Session whose GET stream is still to be opened. The initialize response creates the
	 * session before the protocol version is negotiated, so the stream is opened with the
	 * first message sent after initialize, whose context carries the negotiated version.
	 */
	private final AtomicReference<McpTransportSession<Disposable>> pendingStreamSession = new AtomicReference<>();

	/**
	 * Protocol version negotiated during initialization, remembered for requests whose
	 * context does not carry it, such as the DELETE sent when the session is closed.
	 */
	private final AtomicReference<String> negotiatedProtocolVersion = new AtomicReference<>();

	private final List<String> supportedProtocolVersions;

	private final String latestSupportedProtocolVersion;

	/**
	 * Maximum number of bytes read for a single inbound message, whether it arrives on an
	 * SSE stream or as a JSON response body.
	 */
	private final int maxResponseSize;

	private HttpClientStreamableHttpTransport(McpJsonMapper jsonMapper, HttpClient httpClient,
			HttpRequest.Builder requestBuilder, String baseUri, String endpoint, boolean resumableStreams,
			boolean openConnectionOnStartup, McpAsyncHttpClientRequestCustomizer httpRequestCustomizer,
			McpHttpClientTransportAuthorizationErrorHandler authorizationErrorHandler,
			List<String> supportedProtocolVersions, int maxResponseSize) {
		Assert.isTrue(maxResponseSize > 0, "maxResponseSize must be positive");
		this.jsonMapper = jsonMapper;
		this.httpClient = httpClient;
		this.requestBuilder = requestBuilder;
		this.baseUri = URI.create(baseUri);
		this.endpoint = endpoint;
		this.resumableStreams = resumableStreams;
		this.openConnectionOnStartup = openConnectionOnStartup;
		this.authorizationErrorHandler = authorizationErrorHandler;
		this.activeSession.set(createTransportSession());
		this.httpRequestCustomizer = httpRequestCustomizer;
		this.supportedProtocolVersions = Collections.unmodifiableList(supportedProtocolVersions);
		this.latestSupportedProtocolVersion = this.supportedProtocolVersions.stream()
			.sorted(Comparator.reverseOrder())
			.findFirst()
			.get();
		this.maxResponseSize = maxResponseSize;
	}

	@Override
	public List<String> protocolVersions() {
		return supportedProtocolVersions;
	}

	public static Builder builder(String baseUri) {
		return new Builder(baseUri);
	}

	@Override
	public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
		return Mono.defer(() -> {
			this.handler.set(handler);
			if (this.openConnectionOnStartup) {
				logger.debug("Eagerly opening connection on startup");
				return this.reconnect(null).onErrorComplete(t -> {
					logger.warn("Eager connect failed ", t);
					return true;
				}).then();
			}
			return Mono.empty();
		});
	}

	private McpTransportSession<Disposable> createTransportSession() {
		Function<String, Publisher<Void>> onClose = sessionId -> sessionId == null ? Mono.empty()
				: createDelete(sessionId);
		return new DefaultMcpTransportSession(onClose);
	}

	private Publisher<Void> createDelete(String sessionId) {

		var uri = Utils.resolveUri(this.baseUri, this.endpoint);
		return Mono.deferContextual(ctx -> {
			var builder = this.requestBuilder.copy()
				.uri(uri)
				.header("Cache-Control", "no-cache")
				.header(HttpHeaders.MCP_SESSION_ID, sessionId)
				.header(HttpHeaders.PROTOCOL_VERSION,
						ctx.getOrDefault(McpAsyncClient.NEGOTIATED_PROTOCOL_VERSION,
								Objects.requireNonNullElse(this.negotiatedProtocolVersion.get(),
										this.latestSupportedProtocolVersion)))
				.DELETE();
			var transportContext = ctx.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
			return Mono.from(this.httpRequestCustomizer.customize(builder, "DELETE", uri, null, transportContext));
		})
			.flatMap(requestBuilder -> ResponseBodyHandlers.sendAsync(this.httpClient, requestBuilder.build())
				// The response is not inspected, but the body still has to be consumed
				// to release the connection.
				.flatMapMany(response -> ResponseBodyHandlers.drain(response.body(), this.maxResponseSize))
				.then())
			.then();
	}

	@Override
	public void setExceptionHandler(Consumer<Throwable> handler) {
		logger.debug("Exception handler registered");
		this.exceptionHandler.set(handler);
	}

	private void handleException(Throwable t) {
		logger.debug("Handling exception for session {}", sessionIdOrPlaceholder(
				activeSession.get() != null ? activeSession.get().sessionId() : Optional.empty()), t);
		if (t instanceof McpTransportSessionNotFoundException) {
			McpTransportSession<?> invalidSession = this.activeSession.getAndSet(createTransportSession());
			logger.warn("Server does not recognize session {}. Invalidating.", invalidSession.sessionId());
			invalidSession.close();
		}
		Consumer<Throwable> handler = this.exceptionHandler.get();
		if (handler != null) {
			handler.accept(t);
		}
	}

	private void handleExceptionSafely(Throwable t) {
		try {
			handleException(t);
		}
		catch (Exception e) {
			logger.error("Error handling exception {}", t.getMessage(), e);
		}
	}

	@Override
	public Mono<Void> closeGracefully() {
		return Mono.defer(() -> {
			logger.debug("Graceful close triggered");
			McpTransportSession<Disposable> currentSession = this.activeSession
				.getAndSet(ClosedMcpTransportSession.INSTANCE);
			if (currentSession != null) {
				return Mono.from(currentSession.closeGracefully());
			}
			return Mono.empty();
		});
	}

	/**
	 * Every successfully processed event yields exactly one element, empty when it
	 * carries no message, so that callers can tell when the first one has arrived.
	 */
	private Flux<Optional<McpSchema.JSONRPCMessage>> consumeSseStream(Flow.Publisher<List<ByteBuffer>> body,
			McpTransportStream<Disposable> existingStream) {
		Flux<String> lines = ResponseBodyHandlers.decodeLines(body, this.maxResponseSize);
		return ResponseBodyHandlers.decodeSseResponse(lines, this.maxResponseSize).flatMap(sseEvent -> {
			if (!isMessageEvent(sseEvent.event())) {
				logger.debug("Received SSE event with type: {}", sseEvent);
				return Flux.just(Optional.empty());
			}
			String data = sseEvent.data();
			if (data == null || data.isBlank()) {
				logger.debug("Skipping SSE event with empty data (stream primer)");
				return Flux.just(Optional.empty());
			}
			try {
				McpSchema.JSONRPCMessage message = McpSchema.deserializeJsonRpcMessage(this.jsonMapper, data);
				Tuple2<Optional<String>, Iterable<McpSchema.JSONRPCMessage>> idWithMessages = Tuples
					.of(Optional.ofNullable(sseEvent.id()), List.of(message));
				McpTransportStream<Disposable> sessionStream = existingStream != null ? existingStream
						: new DefaultMcpTransportStream<>(this.resumableStreams, this::reconnect);
				return Flux.from(sessionStream.consumeSseStream(Flux.just(idWithMessages))).map(Optional::of);
			}
			catch (IOException e) {
				return Flux.<Optional<McpSchema.JSONRPCMessage>>error(
						new McpTransportException("Error parsing JSON-RPC message: " + data, e));
			}
		});
	}

	private Mono<Disposable> reconnect(McpTransportStream<Disposable> stream) {
		return Mono.deferContextual(ctx -> {
			var rh = this.handler.get();
			if (rh == null) {
				logger.warn("Transport has no request handler registered. Remember to call connect!");
			}

			final Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> requestHandler = rh != null
					? rh : msg -> Mono.error(new IllegalStateException("No request handler"));

			final McpTransportSession<Disposable> transportSession = this.activeSession.get();

			if (ClosedMcpTransportSession.INSTANCE.equals(transportSession)) {
				throw new McpTransportSessionClosedException();
			}

			if (stream != null) {
				logger.debug("Reconnecting stream {} with lastId {}", stream.streamId(), stream.lastId());
			}
			else {
				logger.debug("Reconnecting with no prior stream");
			}

			final AtomicReference<Disposable> disposableRef = new AtomicReference<>();

			Disposable connection = Mono.deferContextual(connectionCtx -> {
				var uri = Utils.resolveUri(this.baseUri, this.endpoint);
				HttpRequest.Builder requestBuilder = this.requestBuilder.copy();

				if (transportSession != null && transportSession.sessionId().isPresent()) {
					requestBuilder = requestBuilder.header(HttpHeaders.MCP_SESSION_ID,
							transportSession.sessionId().get());
				}

				if (stream != null && stream.lastId().isPresent()) {
					requestBuilder = requestBuilder.header(HttpHeaders.LAST_EVENT_ID, stream.lastId().get());
				}

				var builder = requestBuilder.uri(uri)
					.header(HttpHeaders.ACCEPT, TEXT_EVENT_STREAM)
					.header("Cache-Control", "no-cache")
					.header(HttpHeaders.PROTOCOL_VERSION,
							connectionCtx.getOrDefault(McpAsyncClient.NEGOTIATED_PROTOCOL_VERSION,
									this.latestSupportedProtocolVersion))
					.GET();
				var transportContext = connectionCtx.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
				return Mono.from(this.httpRequestCustomizer.customize(builder, "GET", uri, null, transportContext));
			}).flatMapMany(requestBuilder -> {
				var request = requestBuilder.build();
				return ResponseBodyHandlers.sendAsync(this.httpClient, request).flatMapMany(httpResponse -> {
					int statusCode = httpResponse.statusCode();
					if (statusCode == 401 || statusCode == 403) {
						logger.debug("Authorization error in reconnect with code {}", statusCode);
						var requestSnapshot = new HttpRequestSnapshot(request.uri(), request.method(),
								request.headers());
						return ResponseBodyHandlers.drainThenError(httpResponse.body(), this.maxResponseSize,
								new McpHttpClientTransportAuthorizationException(
										"Authorization error connecting to SSE stream", requestSnapshot,
										toResponseInfo(httpResponse)));
					}
					if (statusCode == METHOD_NOT_ALLOWED) {
						logger.debug("The server does not support SSE streams, using request-response mode.");
						return ResponseBodyHandlers.drain(httpResponse.body(), this.maxResponseSize);
					}
					if (statusCode < 200 || statusCode >= 300) {
						return statusError(request, httpResponse);
					}
					String contentType = httpResponse.headers()
						.firstValue(HttpHeaders.CONTENT_TYPE)
						.orElse("")
						.toLowerCase();
					if (!contentType.contains(TEXT_EVENT_STREAM)) {
						return ResponseBodyHandlers.readThenError(httpResponse.body(), this.maxResponseSize,
								"Unrecognized server error when connecting to SSE stream, status code: " + statusCode);
					}
					logger.debug("SSE connection established successfully");
					return consumeSseStream(httpResponse.body(), stream);
				});
			})
				.retryWhen(authorizationErrorRetrySpec()).<McpSchema
						.JSONRPCMessage>handle((message, messages) -> message.ifPresent(messages::next))
				.flatMap(jsonrpcMessage -> requestHandler.apply(Mono.just(jsonrpcMessage)))
				.onErrorComplete(t -> {
					if (t instanceof CompletionException) {
						t = t.getCause();
					}
					this.handleException(t);
					return true;
				})
				.doFinally(s -> {
					Disposable ref = disposableRef.getAndSet(null);
					if (ref != null) {
						transportSession.removeConnection(ref);
					}
				})
				.contextWrite(ctx)
				.subscribe();

			disposableRef.set(connection);
			transportSession.addConnection(connection);
			return Mono.just(connection);
		});

	}

	private static HttpResponse.ResponseInfo toResponseInfo(HttpResponse<Flow.Publisher<List<ByteBuffer>>> response) {
		return new HttpClientResponseInfo(response.statusCode(), response.headers(), response.version());
	}

	private record HttpClientResponseInfo(int statusCode, java.net.http.HttpHeaders headers,
			HttpClient.Version version) implements HttpResponse.ResponseInfo {
	}

	private Retry authorizationErrorRetrySpec() {
		return Retry.from(companion -> companion.flatMap(retrySignal -> {
			if (!(retrySignal.failure() instanceof McpHttpClientTransportAuthorizationException authException)) {
				return Mono.error(retrySignal.failure());
			}
			if (retrySignal.totalRetriesInARow() >= this.authorizationErrorHandler.maxRetries()) {
				return Mono.error(retrySignal.failure());
			}
			return Mono.deferContextual(ctx -> {
				var transportContext = ctx.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
				return Mono
					.from(this.authorizationErrorHandler.handle(authException.getRequestSnapshot(),
							authException.getResponseInfo(), transportContext))
					.switchIfEmpty(Mono.just(false))
					.flatMap(shouldRetry -> shouldRetry ? Mono.just(retrySignal.totalRetries())
							: Mono.error(retrySignal.failure()));
			});
		}));
	}

	public String toString(McpSchema.JSONRPCMessage message) {
		try {
			return this.jsonMapper.writeValueAsString(message);
		}
		catch (IOException e) {
			throw new RuntimeException("Failed to serialize JSON-RPC message", e);
		}
	}

	public Mono<Void> sendMessage(McpSchema.JSONRPCMessage sentMessage) {
		return Mono.create(deliveredSink -> {
			var rh = this.handler.get();
			if (rh == null) {
				logger.warn("Transport has no request handler registered. Remember to call connect!");
			}

			final Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> requestHandler = rh != null
					? rh : msg -> Mono.error(new IllegalStateException("No request handler"));

			var transportSession = this.activeSession.get();

			if (ClosedMcpTransportSession.INSTANCE.equals(transportSession)) {
				throw new McpTransportSessionClosedException();
			}

			logger.debug("Sending message {}", sentMessage);

			final AtomicReference<Disposable> disposableRef = new AtomicReference<>();

			Disposable connection = Mono.deferContextual(ctx -> {
				HttpRequest.Builder requestBuilder = this.requestBuilder.copy();

				if (transportSession != null && transportSession.sessionId().isPresent()) {
					requestBuilder = requestBuilder.header(HttpHeaders.MCP_SESSION_ID,
							transportSession.sessionId().get());
				}

				String jsonBody = this.toString(sentMessage);
				var uri = Utils.resolveUri(this.baseUri, this.endpoint);
				var builder = requestBuilder.uri(uri)
					.header(HttpHeaders.ACCEPT, APPLICATION_JSON + ", " + TEXT_EVENT_STREAM)
					.header(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_UTF8)
					.header(HttpHeaders.CACHE_CONTROL, "no-cache");
				// Per the Streamable HTTP transport spec, the MCP-Protocol-Version header
				// is required on all requests after initialization completes. The
				// initialize request itself carries no negotiated version yet -- the
				// client's supported versions are conveyed in the request body for
				// server-side negotiation -- so the header must not be sent.
				if (!isInitializeRequest(sentMessage)) {
					ctx.<String>getOrEmpty(McpAsyncClient.NEGOTIATED_PROTOCOL_VERSION)
						.ifPresent(this.negotiatedProtocolVersion::set);
					builder = builder.header(HttpHeaders.PROTOCOL_VERSION, ctx
						.getOrDefault(McpAsyncClient.NEGOTIATED_PROTOCOL_VERSION, this.latestSupportedProtocolVersion));
				}
				// Per SEP-2243, mirror the JSON-RPC method and, where applicable, the
				// target name/URI in dedicated headers so the server can validate
				// them without parsing the body.
				if (sentMessage instanceof McpSchema.JSONRPCRequest jsonrpcRequest) {
					builder = builder.header(HttpHeaders.MCP_METHOD, jsonrpcRequest.method());
					String name = extractNameFromParams(jsonrpcRequest.method(), jsonrpcRequest.params());
					if (name != null) {
						builder = builder.header(HttpHeaders.MCP_NAME, HttpHeaders.encodeHeaderValue(name));
					}
				}
				else if (sentMessage instanceof McpSchema.JSONRPCNotification jsonrpcNotification) {
					builder = builder.header(HttpHeaders.MCP_METHOD, jsonrpcNotification.method());
				}

				builder = builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody));
				var transportContext = ctx.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
				return Mono
					.from(this.httpRequestCustomizer.customize(builder, "POST", uri, jsonBody, transportContext));
			}).flatMapMany(requestBuilder -> {
				var request = requestBuilder.build();
				return ResponseBodyHandlers.sendAsync(this.httpClient, request).flatMapMany(httpResponse -> {
					int statusCode = httpResponse.statusCode();
					if (statusCode == 401 || statusCode == 403) {
						logger.debug("Authorization error in sendMessage with code {}", statusCode);
						var requestSnapshot = new HttpRequestSnapshot(request.uri(), request.method(),
								request.headers());
						return ResponseBodyHandlers.drainThenError(httpResponse.body(), this.maxResponseSize,
								new McpHttpClientTransportAuthorizationException(
										"Authorization error when sending message", requestSnapshot,
										toResponseInfo(httpResponse)));
					}

					boolean sessionCreated = transportSession
						.markInitialized(httpResponse.headers().firstValue("mcp-session-id").orElse(null));
					if (isInitializeRequest(sentMessage)) {
						// The GET stream must carry the negotiated MCP-Protocol-Version,
						// which is not known until the initialize result is processed.
						if (sessionCreated) {
							this.pendingStreamSession.set(transportSession);
						}
					}
					else if (sessionCreated || this.pendingStreamSession.compareAndSet(transportSession, null)) {
						// Fails only when the transport has been closed in the meantime,
						// in which case there is no stream left to open.
						reconnect(null).contextWrite(deliveredSink.contextView()).subscribe(ignored -> {
						}, t -> logger.debug("Not opening the SSE stream: {}", t.getMessage()));
					}

					if (statusCode < 200 || statusCode >= 300) {
						return statusError(request, httpResponse);
					}

					String sessionRepresentation = sessionIdOrPlaceholder(
							request.headers().firstValue(HttpHeaders.MCP_SESSION_ID));
					String contentType = httpResponse.headers()
						.firstValue(HttpHeaders.CONTENT_TYPE)
						.orElse("")
						.toLowerCase();
					String contentLength = httpResponse.headers().firstValue(HttpHeaders.CONTENT_LENGTH).orElse(null);

					if (contentType.isBlank() || "0".equals(contentLength) || statusCode == 202) {
						logger.debug("No body returned for POST in session {}", sessionRepresentation);
						return ResponseBodyHandlers.<Optional<McpSchema.JSONRPCMessage>>drain(httpResponse.body(),
								this.maxResponseSize)
							.startWith(Optional.empty());
					}
					else if (contentType.contains(TEXT_EVENT_STREAM)) {
						return consumeSseStream(httpResponse.body(), null);
					}
					else if (contentType.contains(APPLICATION_JSON)) {
						return ResponseBodyHandlers.decodeAggregateResponse(httpResponse.body(),
								this.maxResponseSize).<Optional<McpSchema.JSONRPCMessage>>handle((data, messages) -> {
									if (sentMessage instanceof McpSchema.JSONRPCNotification) {
										logger.warn("Notification: {} received non-compliant response: {}", sentMessage,
												Utils.hasText(data) ? data : "[empty]");
										messages.next(Optional.empty());
										return;
									}
									try {
										messages
											.next(Optional.of(McpSchema.deserializeJsonRpcMessage(jsonMapper, data)));
									}
									catch (IOException e) {
										messages.error(new McpTransportException(
												"Error deserializing JSON-RPC message: " + data, e));
									}
								})
							.flux();
					}

					logger.warn("Unknown media type {} returned for POST in session {}", contentType,
							sessionRepresentation);
					return ResponseBodyHandlers.drainThenError(httpResponse.body(), this.maxResponseSize,
							new McpTransportException("Unknown media type returned: " + contentType));
				});
			})
				.retryWhen(authorizationErrorRetrySpec())
				.onErrorMap(CompletionException.class, t -> t.getCause())
				// sendMessage() is resolved by the first signal only: any later failure
				// is
				// merely handled below, as sendMessage() has already completed by then.
				// An exchange ending without any event still means the server accepted
				// the message, so completion resolves it successfully too.
				.switchOnFirst((first, messages) -> {
					if (first.isOnError()) {
						// Handled before failing sendMessage(), so that a session the
						// server does not recognise is already invalidated by the time
						// the caller learns about it. Consumed here so that it is not
						// handled a second time below.
						// Detached from the session first: invalidating the session
						// closes it, which would otherwise dispose this very exchange and
						// complete sendMessage() through doOnCancel below.
						Disposable ref = disposableRef.getAndSet(null);
						if (ref != null) {
							transportSession.removeConnection(ref);
						}
						handleExceptionSafely(first.getThrowable());
						deliveredSink.error(first.getThrowable());
						return Flux.empty();
					}
					deliveredSink.success();
					return messages;
				}).<McpSchema
						.JSONRPCMessage>handle((message, messages) -> message.ifPresent(messages::next))
				.flatMap(jsonRpcMessage -> requestHandler.apply(Mono.just(jsonRpcMessage)))
				.doFinally(s -> {
					Disposable ref = disposableRef.getAndSet(null);
					if (ref != null) {
						transportSession.removeConnection(ref);
					}
				})
				.onErrorComplete(t -> {
					handleExceptionSafely(t);
					return true;
				})
				// Closing the session before the first signal cancels the exchange:
				// complete sendMessage() instead of leaving it pending. A no-op once it
				// has resolved.
				.doOnCancel(deliveredSink::success)
				.contextWrite(deliveredSink.contextView())
				.subscribe();

			disposableRef.set(connection);
			transportSession.addConnection(connection);
		});

	}

	/**
	 * Fails the exchange over a response with an error status. A session id the server
	 * does not recognise invalidates the session; any other failure carries the response
	 * body, which is what the server said about it.
	 */
	private <T> Flux<T> statusError(HttpRequest request, HttpResponse<Flow.Publisher<List<ByteBuffer>>> response) {
		int statusCode = response.statusCode();
		// Classify the response against the session id that this very request carried,
		// rather than the one currently held by the session, which can be established
		// concurrently. Some implementations return 400 rather than 404 for a session id
		// they do not know about.
		// https://github.com/modelcontextprotocol/typescript-sdk/issues/389
		Optional<String> sessionId = request.headers().firstValue(HttpHeaders.MCP_SESSION_ID);
		if ((statusCode == NOT_FOUND || statusCode == BAD_REQUEST) && sessionId.isPresent()) {
			logger.debug("Session not found for session ID: {}", sessionId.get());
			return ResponseBodyHandlers.drainThenError(response.body(), this.maxResponseSize,
					new McpTransportSessionNotFoundException(sessionId.get()));
		}
		String failure = statusCode == NOT_FOUND ? "Server Not Found. Status code:" + statusCode
				: statusCode == BAD_REQUEST ? "Bad Request. Status code:" + statusCode
						: "Received unexpected status code: " + statusCode;
		return ResponseBodyHandlers.readThenError(response.body(), this.maxResponseSize, failure);
	}

	private static String sessionIdOrPlaceholder(Optional<String> sessionId) {
		return sessionId.orElse("[missing_session_id]");
	}

	@Override
	public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
		return this.jsonMapper.convertValue(data, typeRef);
	}

	private static boolean isInitializeRequest(McpSchema.JSONRPCMessage message) {
		return message instanceof McpSchema.JSONRPCRequest request
				&& McpSchema.METHOD_INITIALIZE.equals(request.method());
	}

	/**
	 * Extracts the name or URI of the tool, prompt, or resource referenced by a request,
	 * used to populate the SEP-2243 {@code Mcp-Name} header.
	 * @param method the JSON-RPC method of the request
	 * @param params the request parameters
	 * @return the target name or URI when the method references one, otherwise
	 * {@code null}
	 */
	private String extractNameFromParams(String method, Object params) {
		if (params == null) {
			return null;
		}

		try {
			return switch (method) {
				case McpSchema.METHOD_TOOLS_CALL ->
					this.jsonMapper.convertValue(params, new TypeRef<McpSchema.CallToolRequest>() {
					}).name();
				case McpSchema.METHOD_PROMPT_GET ->
					this.jsonMapper.convertValue(params, new TypeRef<McpSchema.GetPromptRequest>() {
					}).name();
				case McpSchema.METHOD_RESOURCES_READ ->
					this.jsonMapper.convertValue(params, new TypeRef<McpSchema.ReadResourceRequest>() {
					}).uri();
				case McpSchema.METHOD_RESOURCES_SUBSCRIBE ->
					this.jsonMapper.convertValue(params, new TypeRef<McpSchema.SubscribeRequest>() {
					}).uri();
				case McpSchema.METHOD_RESOURCES_UNSUBSCRIBE ->
					this.jsonMapper.convertValue(params, new TypeRef<McpSchema.UnsubscribeRequest>() {
					}).uri();
				default -> null;
			};
		}
		catch (Exception e) {
			logger.debug("Failed to extract name from params for method {}: {}", method, e.getMessage());
			return null;
		}
	}

	/**
	 * Builder for {@link HttpClientStreamableHttpTransport}.
	 */
	public static class Builder {

		private final String baseUri;

		private McpJsonMapper jsonMapper;

		private HttpClient.Builder clientBuilder = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1);

		private String endpoint = DEFAULT_ENDPOINT;

		private boolean resumableStreams = true;

		private boolean openConnectionOnStartup = false;

		private HttpRequest.Builder requestBuilder = HttpRequest.newBuilder();

		private final List<McpAsyncHttpClientRequestCustomizer> httpRequestCustomizers = new ArrayList<>();

		private Duration connectTimeout = Duration.ofSeconds(10);

		private List<String> supportedProtocolVersions = List.of(ProtocolVersions.MCP_2025_03_26,
				ProtocolVersions.MCP_2025_06_18, ProtocolVersions.MCP_2025_11_25);

		private McpHttpClientTransportAuthorizationErrorHandler authorizationErrorHandler = McpHttpClientTransportAuthorizationErrorHandler.NOOP;

		private int maxResponseSize = DEFAULT_MAX_RESPONSE_SIZE;

		/**
		 * Creates a new builder with the specified base URI.
		 * @param baseUri the base URI of the MCP server
		 */
		private Builder(String baseUri) {
			Assert.hasText(baseUri, "baseUri must not be empty");
			this.baseUri = baseUri;
		}

		/**
		 * Sets the HTTP client builder.
		 * @param clientBuilder the HTTP client builder
		 * @return this builder
		 */
		public Builder clientBuilder(HttpClient.Builder clientBuilder) {
			Assert.notNull(clientBuilder, "clientBuilder must not be null");
			this.clientBuilder = clientBuilder;
			return this;
		}

		/**
		 * Customizes the HTTP client builder.
		 * @param clientCustomizer the consumer to customize the HTTP client builder
		 * @return this builder
		 */
		public Builder customizeClient(final Consumer<HttpClient.Builder> clientCustomizer) {
			Assert.notNull(clientCustomizer, "clientCustomizer must not be null");
			clientCustomizer.accept(clientBuilder);
			return this;
		}

		/**
		 * Sets the HTTP request builder.
		 * @param requestBuilder the HTTP request builder
		 * @return this builder
		 */
		public Builder requestBuilder(HttpRequest.Builder requestBuilder) {
			Assert.notNull(requestBuilder, "requestBuilder must not be null");
			this.requestBuilder = requestBuilder;
			return this;
		}

		/**
		 * Configure a custom {@link McpJsonMapper} implementation to use.
		 * @param jsonMapper instance to use
		 * @return the builder instance
		 */
		public Builder jsonMapper(McpJsonMapper jsonMapper) {
			Assert.notNull(jsonMapper, "jsonMapper must not be null");
			this.jsonMapper = jsonMapper;
			return this;
		}

		/**
		 * Configure the endpoint to make HTTP requests against.
		 * @param endpoint endpoint to use
		 * @return the builder instance
		 */
		public Builder endpoint(String endpoint) {
			Assert.hasText(endpoint, "endpoint must be a non-empty String");
			this.endpoint = endpoint;
			return this;
		}

		/**
		 * Configure whether to use the stream resumability feature by keeping track of
		 * SSE event ids.
		 * @param resumableStreams if {@code true} event ids will be tracked and upon
		 * disconnection, the last seen id will be used upon reconnection as a header to
		 * resume consuming messages.
		 * @return the builder instance
		 */
		public Builder resumableStreams(boolean resumableStreams) {
			this.resumableStreams = resumableStreams;
			return this;
		}

		/**
		 * Configure whether the client should open an SSE connection upon startup. Not
		 * all servers support this (although it is in theory possible with the current
		 * specification), so use with caution. By default, this value is {@code false}.
		 * @param openConnectionOnStartup if {@code true} the {@link #connect(Function)}
		 * method call will try to open an SSE connection before sending any JSON-RPC
		 * request
		 * @return the builder instance
		 */
		public Builder openConnectionOnStartup(boolean openConnectionOnStartup) {
			this.openConnectionOnStartup = openConnectionOnStartup;
			return this;
		}

		/**
		 * Sets the customizer for {@link HttpRequest.Builder}, to modify requests before
		 * executing them. The customizer is internally converted to
		 * {@link McpAsyncHttpClientRequestCustomizer}.
		 * <p>
		 * This replaces all customizers previously registered on this builder.
		 * <p>
		 * Do NOT use a blocking {@link McpSyncHttpClientRequestCustomizer} in a
		 * non-blocking context. Use
		 * {@link #asyncHttpRequestCustomizer(McpAsyncHttpClientRequestCustomizer)}
		 * instead.
		 * @param syncHttpRequestCustomizer the request customizer
		 * @return this builder
		 * @deprecated Use {@link #addHttpRequestCustomizer} instead.
		 */
		@Deprecated
		public Builder httpRequestCustomizer(McpSyncHttpClientRequestCustomizer syncHttpRequestCustomizer) {
			Assert.notNull(syncHttpRequestCustomizer, "syncHttpRequestCustomizer must not be null");
			this.httpRequestCustomizers.clear();
			return addHttpRequestCustomizer(syncHttpRequestCustomizer);
		}

		/**
		 * Sets the customizer for {@link HttpRequest.Builder}, to modify requests before
		 * executing them.
		 * <p>
		 * This replaces all customizers previously registered on this builder.
		 * <p>
		 * Do NOT use a blocking implementation in a non-blocking context.
		 * @param asyncHttpRequestCustomizer the request customizer
		 * @return this builder
		 * @deprecated Use {@link #addAsyncHttpRequestCustomizer} instead.
		 */
		@Deprecated
		public Builder asyncHttpRequestCustomizer(McpAsyncHttpClientRequestCustomizer asyncHttpRequestCustomizer) {
			Assert.notNull(asyncHttpRequestCustomizer, "asyncHttpRequestCustomizer must not be null");
			this.httpRequestCustomizers.clear();
			return addAsyncHttpRequestCustomizer(asyncHttpRequestCustomizer);
		}

		/**
		 * Adds a customizer for {@link HttpRequest.Builder}, to modify requests before
		 * executing them. Customizers are applied in the order they are added, after
		 * those already registered on this builder. The customizer is internally
		 * converted to {@link McpAsyncHttpClientRequestCustomizer}.
		 * <p>
		 * Do NOT use a blocking {@link McpSyncHttpClientRequestCustomizer} in a
		 * non-blocking context. Use
		 * {@link #addAsyncHttpRequestCustomizer(McpAsyncHttpClientRequestCustomizer)}
		 * instead.
		 * @param syncHttpRequestCustomizer the request customizer
		 * @return this builder
		 */
		public Builder addHttpRequestCustomizer(McpSyncHttpClientRequestCustomizer syncHttpRequestCustomizer) {
			Assert.notNull(syncHttpRequestCustomizer, "syncHttpRequestCustomizer must not be null");
			this.httpRequestCustomizers.add(McpAsyncHttpClientRequestCustomizer.fromSync(syncHttpRequestCustomizer));
			return this;
		}

		/**
		 * Adds a customizer for {@link HttpRequest.Builder}, to modify requests before
		 * executing them. Customizers are applied in the order they are added, after
		 * those already registered on this builder.
		 * <p>
		 * Do NOT use a blocking implementation in a non-blocking context.
		 * @param asyncHttpRequestCustomizer the request customizer
		 * @return this builder
		 */
		public Builder addAsyncHttpRequestCustomizer(McpAsyncHttpClientRequestCustomizer asyncHttpRequestCustomizer) {
			Assert.notNull(asyncHttpRequestCustomizer, "asyncHttpRequestCustomizer must not be null");
			this.httpRequestCustomizers.add(asyncHttpRequestCustomizer);
			return this;
		}

		/**
		 * Provides access to the mutable list of request customizers registered on this
		 * builder, so they can be inspected, reordered, added or removed. Customizers are
		 * applied in list order. Synchronous customizers registered through
		 * {@link #httpRequestCustomizer(McpSyncHttpClientRequestCustomizer)} or
		 * {@link #addHttpRequestCustomizer(McpSyncHttpClientRequestCustomizer)} appear in
		 * the list wrapped as {@link McpAsyncHttpClientRequestCustomizer}.
		 * @param customizersConsumer a consumer of the list of customizers
		 * @return this builder
		 */
		public Builder asyncHttpRequestCustomizers(
				Consumer<List<McpAsyncHttpClientRequestCustomizer>> customizersConsumer) {
			Assert.notNull(customizersConsumer, "customizersConsumer must not be null");
			customizersConsumer.accept(this.httpRequestCustomizers);
			return this;
		}

		/**
		 * Sets the handler to be used when the server responds with HTTP 401 or HTTP 403
		 * when sending a message.
		 * @param authorizationErrorHandler the handler
		 * @return this builder
		 * @deprecated in favor of
		 * {@link #authorizationErrorHandler(McpHttpClientTransportAuthorizationErrorHandler)}
		 */
		@Deprecated(forRemoval = true, since = "2.0.0")
		public Builder authorizationErrorHandler(McpHttpClientAuthorizationErrorHandler authorizationErrorHandler) {
			this.authorizationErrorHandler = new McpHttpClientTransportAuthorizationErrorHandler() {
				@Override
				public Publisher<Boolean> handle(HttpRequestSnapshot requestSnapshot,
						HttpResponse.ResponseInfo responseInfo, McpTransportContext context) {
					return authorizationErrorHandler.handle(responseInfo, context);
				}

				@Override
				public int maxRetries() {
					return authorizationErrorHandler.maxRetries();
				}
			};
			return this;
		}

		/**
		 * Sets the handler to be used when the server responds with HTTP 401 or HTTP 403
		 * when sending a message.
		 * @param authorizationErrorHandler the handler
		 * @return this builder
		 */
		public Builder authorizationErrorHandler(
				McpHttpClientTransportAuthorizationErrorHandler authorizationErrorHandler) {
			this.authorizationErrorHandler = authorizationErrorHandler;
			return this;
		}

		/**
		 * Sets the connection timeout for the HTTP client.
		 * @param connectTimeout the connection timeout duration
		 * @return this builder
		 */
		public Builder connectTimeout(Duration connectTimeout) {
			Assert.notNull(connectTimeout, "connectTimeout must not be null");
			this.connectTimeout = connectTimeout;
			return this;
		}

		/**
		 * Sets the list of supported protocol versions used in version negotiation. By
		 * default, the client will send the latest of those versions in the
		 * {@code MCP-Protocol-Version} header.
		 * <p>
		 * Setting this value only updates the values used in version negotiation, and
		 * does NOT impact the actual capabilities of the transport. It should only be
		 * used for compatibility with servers having strict requirements around the
		 * {@code MCP-Protocol-Version} header.
		 * @param supportedProtocolVersions protocol versions supported by this transport
		 * @return this builder
		 * @see <a href=
		 * "https://modelcontextprotocol.io/specification/2024-11-05/basic/lifecycle#version-negotiation">version
		 * negotiation specification</a>
		 * @see <a href=
		 * "https://modelcontextprotocol.io/specification/2025-06-18/basic/transports#protocol-version-header">Protocol
		 * Version Header</a>
		 */
		public Builder supportedProtocolVersions(List<String> supportedProtocolVersions) {
			Assert.notEmpty(supportedProtocolVersions, "supportedProtocolVersions must not be empty");
			this.supportedProtocolVersions = Collections.unmodifiableList(supportedProtocolVersions);
			return this;
		}

		/**
		 * Sets the maximum number of bytes read for a single inbound message, whether it
		 * arrives on an SSE stream or as a JSON response body. A peer that sends a larger
		 * message (or never terminates one) has its stream aborted instead of forcing the
		 * transport to buffer it in memory. Defaults to 16MiB.
		 *
		 * <p>
		 * The bound applies per message, not to the stream as a whole: a long-lived SSE
		 * stream may deliver any number of messages, each up to this size. SSE field
		 * framing is allowed a small amount of headroom on top of this size, so a message
		 * of exactly this many bytes is still accepted.
		 * @param maxResponseSize the maximum inbound message size, in bytes
		 * @return this builder
		 */
		public Builder maxResponseSize(int maxResponseSize) {
			Assert.isTrue(maxResponseSize > 0, "maxResponseSize must be positive");
			this.maxResponseSize = maxResponseSize;
			return this;
		}

		/**
		 * Construct a fresh instance of {@link HttpClientStreamableHttpTransport} using
		 * the current builder configuration.
		 * @return a new instance of {@link HttpClientStreamableHttpTransport}
		 */
		public HttpClientStreamableHttpTransport build() {
			HttpClient httpClient = this.clientBuilder.connectTimeout(this.connectTimeout).build();
			return new HttpClientStreamableHttpTransport(jsonMapper == null ? McpJsonDefaults.getMapper() : jsonMapper,
					httpClient, requestBuilder, baseUri, endpoint, resumableStreams, openConnectionOnStartup,
					httpRequestCustomizer(), authorizationErrorHandler, supportedProtocolVersions, maxResponseSize);
		}

		private McpAsyncHttpClientRequestCustomizer httpRequestCustomizer() {
			Assert.noNullElements(this.httpRequestCustomizers, "httpRequestCustomizers must not contain null elements");
			return switch (this.httpRequestCustomizers.size()) {
				case 0 -> McpAsyncHttpClientRequestCustomizer.NOOP;
				case 1 -> this.httpRequestCustomizers.get(0);
				default -> new DelegatingMcpAsyncHttpClientRequestCustomizer(List.copyOf(this.httpRequestCustomizers));
			};
		}

	}

}
