# Roadmap

## Spec Implementation Tracking

The SDK tracks implementation of MCP spec components via GitHub Projects, with a dedicated project board for each spec revision. For example, see the [2025-11-25 spec revision board](https://github.com/orgs/modelcontextprotocol/projects/26/views/1).

## Current Focus Areas

### 2.x — Current Line (2025-11-25 and 2026-07-28 specs)

The current release line is **2.2.x** (latest: [2.2.1](https://github.com/modelcontextprotocol/java-sdk/releases/tag/v2.2.1), December 2026). It supports two generations of the protocol side by side:

- The client and server for the [2025-11-25 MCP specification revision](https://modelcontextprotocol.io/specification/2025-11-25).
- A client and a stateless server for the [2026-07-28 MCP specification revision](https://modelcontextprotocol.io/specification/2026-07-28), in the `io.modelcontextprotocol.modern` packages, with HTTP and STDIO transports. Their API may change in minor releases until 3.0. See [MCP Client (2026-07-28)](docs/client-modern.md) and [MCP Server (2026-07-28)](docs/server-modern.md).

Parts of the 2026-07-28 revision are not implemented yet, including Tasks and other extensions on the client, and Tasks on the server. See the "Not Yet Supported" sections of the [client](docs/client-modern.md#not-yet-supported) and [server](docs/server-modern.md#not-yet-supported) documentation.

Only the **2.2.x** (`main`) and **2.1.x** (maintenance) release lines are supported, see [VERSIONING.md](VERSIONING.md#release-lines). Older release lines, including 1.x and 0.x, no longer receive updates, including security fixes. Users on 1.x or 0.x are encouraged to upgrade via the [v2 migration guide](MIGRATION-2.0.md). See the [GitHub Releases](https://github.com/modelcontextprotocol/java-sdk/releases) for the release history.

### 3.x — Next Major Version

The next major version, **3.x**, is where the API of the 2026-07-28 client and server stops changing in minor releases.

### SDK Tiering

The Java SDK is an official [Tier 2 SDK](https://modelcontextprotocol.io/community/sdk-tiers) committed to full protocol support: new spec revisions are implemented within the Tier 2 six-month window, with conformance continuously verified against the [MCP conformance suite](https://github.com/modelcontextprotocol/conformance) in CI. Once caught up on the most recent specification revision, we aim for Tier 1: fully supporting new specification features on the day of their release.

### Future Directions

Major version updates will align with MCP specification changes and breaking API changes as needed. The SDK is designed to evolve with the Java ecosystem, including:

- Virtual Threads and Structured Concurrency support
- Additional transport implementations
- Performance optimizations

Development is tracked via [GitHub Issues](https://github.com/modelcontextprotocol/java-sdk/issues) and [GitHub Projects](https://github.com/orgs/modelcontextprotocol/projects).
