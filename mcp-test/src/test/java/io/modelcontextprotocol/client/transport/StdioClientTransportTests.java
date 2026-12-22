/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.client.transport;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.modelcontextprotocol.spec.McpSchema;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import static io.modelcontextprotocol.util.McpJsonMapperUtils.JSON_MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for {@link StdioClientTransport}.
 *
 * @author Daniel Garnier-Moiroux
 */
class StdioClientTransportTests {

	private final PrintStream originalOut = System.out;

	private final PrintStream originalErr = System.err;

	private ByteArrayOutputStream testErr;

	@BeforeEach
	void setUp() {
		testErr = new ByteArrayOutputStream();
		PrintStream testOutPrintStream = new PrintStream(testErr, true);
		System.setOut(testOutPrintStream);
		System.setErr(testOutPrintStream);
	}

	@AfterEach
	void tearDown() {
		System.setOut(originalOut);
		System.setErr(originalErr);
	}

	@Test
	void shouldReadUtf8MessagesFromServerWithNonUtf8DefaultCharset() throws Exception {
		// Spawn a subprocess with a non-UTF-8 default charset that writes a JSON-RPC
		// notification containing multi-byte UTF-8 characters to stdout. The client
		// transport must decode the stream as UTF-8 regardless of the platform default.
		String javaHome = System.getProperty("java.home");
		String classpath = System.getProperty("java.class.path");
		ServerParameters params = ServerParameters.builder(javaHome + "/bin/java")
			.args("-Dfile.encoding=ISO-8859-1", "-cp", classpath, StdioUtf8EchoProcess.class.getName())
			.build();

		StdioClientTransport transport = new StdioClientTransport(params, JSON_MAPPER);
		try {
			AtomicReference<McpSchema.JSONRPCMessage> received = new AtomicReference<>();
			CountDownLatch latch = new CountDownLatch(1);

			StepVerifier.create(transport.connect(msg -> {
				return msg.doOnNext(m -> {
					received.set(m);
					latch.countDown();
				});
			})).verifyComplete();

			assertThat(latch.await(10, TimeUnit.SECONDS)).as("message received within timeout").isTrue();

			McpSchema.JSONRPCMessage message = received.get();
			assertThat(message).isInstanceOf(McpSchema.JSONRPCNotification.class);
			McpSchema.JSONRPCNotification notification = (McpSchema.JSONRPCNotification) message;
			assertThat(notification.method()).isEqualTo("utf8test");

			@SuppressWarnings("unchecked")
			Map<String, Object> msgParams = (Map<String, Object>) notification.params();
			assertThat(msgParams.get("message")).isEqualTo("한글 漢字 café 🎉");
		}
		finally {
			StepVerifier.create(transport.closeGracefully()).verifyComplete();
		}
	}

	@Test
	void shouldRejectInboundMessageExceedingMaxSize() throws Exception {
		// A server process that emits an endless line with no newline terminator. A
		// plain BufferedReader#readLine would buffer it all; the bounded reader must
		// abort instead of exhausting memory.
		int maxSize = 1024;
		ServerParameters params = ServerParameters.builder("sh").args("-c", "while :; do printf a; done").build();

		StdioClientTransport transport = new StdioClientTransport(params, JSON_MAPPER, maxSize);
		try {
			StepVerifier.create(transport.connect(msg -> msg)).verifyComplete();

			Awaitility.await()
				.atMost(Duration.ofSeconds(5))
				.pollInterval(Duration.ofMillis(100))
				.untilAsserted(() -> assertThat(testErr.toString())
					.contains("Inbound message exceeds the maximum allowed size"));
		}
		finally {
			StepVerifier.create(transport.closeGracefully()).verifyComplete();
		}
	}

}
