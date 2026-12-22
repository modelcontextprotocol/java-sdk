/*
 * Copyright 2024-2024 the original author or authors.
 */

package io.modelcontextprotocol.client.transport;

import java.nio.charset.StandardCharsets;

/**
 * Minimal subprocess for testing UTF-8 encoding in {@link StdioClientTransport}.
 *
 * <p>
 * Spawned with {@code -Dfile.encoding=ISO-8859-1} to verify that the client transport
 * reads multi-byte UTF-8 characters correctly regardless of the JVM default charset. The
 * process writes a JSON-RPC notification containing non-ASCII characters to stdout, then
 * exits.
 *
 * @see StdioClientTransportTests#shouldReadUtf8MessagesFromServerWithNonUtf8DefaultCharset
 */
public class StdioUtf8EchoProcess {

	public static void main(String[] args) throws Exception {
		// Write a JSON-RPC notification with multi-byte UTF-8 content to stdout.
		// StdioClientTransport reads stdout line-by-line, so we include a trailing
		// newline.
		String jsonRpcNotification = "{\"jsonrpc\":\"2.0\",\"method\":\"utf8test\","
				+ "\"params\":{\"message\":\"한글 漢字 café 🎉\"}}\n";
		System.out.write(jsonRpcNotification.getBytes(StandardCharsets.UTF_8));
		System.out.flush();

		// Keep the process alive briefly so the client transport can read the message
		// before the stream closes.
		Thread.sleep(500);
	}

}
