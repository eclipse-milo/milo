# Project Context

**Tech Stack:** Java 17 library, built with JDK 21 managed through `mise`, Maven multi-module

Milo is an open-source OPC UA (IEC 62541) implementation for Java, enabling
industrial communication and IoT integration. It provides a complete client/server
SDK for building OPC UA applications.

**Architecture:**

- **opc-ua-stack**: Low-level protocol layer (encoding, transport, security, channels)
- **opc-ua-sdk**: High-level API layer — the primary API for most applications

## Key Entry Points

- Client API: `opc-ua-sdk/sdk-client/src/main/java/org/eclipse/milo/opcua/sdk/client/OpcUaClient.java`
- Server API: `opc-ua-sdk/sdk-server/src/main/java/org/eclipse/milo/opcua/sdk/server/OpcUaServer.java`
- Examples: `milo-examples/client-examples/` and `milo-examples/server-examples/`

## Building

| Command                              | Purpose                                    |
|--------------------------------------|--------------------------------------------|
| `mise install`                       | Install pinned Java and Maven tools        |
| `mise trust .mise.toml`              | Trust the local mise config when prompted  |
| `mise exec -- mvn -q clean compile`  | Compile without tests                      |
| `mise exec -- mvn -q clean verify`   | Full build with tests and formatting check |
| `mise exec -- mvn -q spotless:apply` | Fix code formatting issues                 |

## Testing

This project keeps a deliberately small test suite. Agents write tests cheaply, and each
permanent test costs time to read, run, and maintain. The suite holds tests that record
hard-won experience and protect behavior readers could miss in the code.

Before running any tests, read `.claude/docs/running-tests.md` for module targeting flags and
invocation patterns, and `.claude/docs/test-documentation-and-quality-guidelines.md` for test
quality expectations. Run the full suite with `mise exec -- mvn -q clean verify`.

### During development

Write as many tests as you need. Tests are a good way to verify your work, and you can use
them freely while working.

### Before merge

Prune new tests as a separate step once the change works. Expect to delete 80% or more of
the tests you wrote for the change. Treat that figure as calibration. Skip filler tests
and delete all the new tests if none meet the criteria below.

Keep a test when it does one of the following.

- Reproduces a bug or regression that actually occurred. Write it to fail first, then
  fix the code.
- Enforces a tricky or non-obvious constraint that a reasonable rewrite could silently
  break, such as an invariant, an ordering or concurrency requirement, a boundary
  condition, or a rule from an external specification.

Prune tests that restate the implementation, cover guarantees visible to the compiler or
obvious in the code, assert on internal structure or mock interactions, or exist to raise
coverage. When unsure, ask what a failure a year from now would teach a reader who can
already see the code. Delete the test if the answer is unclear.

### Tests that stay

- Give each kept test a comment explaining the bug it reproduces or the constraint it
  protects. See it fail in a normal run of the suite before you keep it, either before
  the fix or by briefly breaking the constraint.
- Keep existing tests and preserve what they check. If a change makes a test obsolete,
  remove it and explain why.
  If a change deliberately changes the behavior a test checks, update it and explain why.
  If an existing failure appears to be a problem with the test, leave it in place and report
  it. During an audit assigned by the maintainer, apply the same retention criteria to
  existing tests.
- Run the full suite before and after pruning. In the pull request, state how you verified
  the change and which tests you kept or removed.

## Documentation

Before adding or updating Java/Kotlin documentation, read
`.claude/docs/documentation-guidelines.md`.

When creating a new Java package, substantially changing a package's responsibilities, or touching a
package whose data flow, lifecycle, runtime boundaries, or collaboration model are non-obvious, add
or update a `package-info.java` file. Prefer high-level, onboarding-focused package documentation
that explains how the package fits together, even when the package is not being annotated with
`@NullMarked`.

Keep class and method docs caller-focused. Use package docs for the broader mental model: ownership,
data flow, validation layers, runtime boundaries, invariants, and extension guidance.

## Additional Resources

- Testing patterns: `.claude/docs/running-tests.md`
- Test documentation and quality: `.claude/docs/test-documentation-and-quality-guidelines.md`
- Java conventions: `.claude/docs/java-coding-conventions.md`
- Dependencies: `.claude/docs/dependencies.md`

## Verification

Use these steps to verify any completed work. Implementation plans should include these as success criteria.

1. **Format and compile** using the `maven-command-runner` agent:
    - `mise exec -- mvn -q spotless:apply` - Format code
    - `mise exec -- mvn -q clean compile` - Compile (skip tests)
2. **Test** using the `maven-command-runner` agent when the change adds, removes, or modifies
   tests: run the full suite before and after pruning, as described in [Testing](#testing).

No separate review-agent gate is required. Reviews are handled manually or by workflow-specific
gates when requested.

Before committing, ensure all verification steps pass.

---

> **Build Rule:** ALWAYS use the `maven-command-runner` agent for Maven commands.
> - Codex: delegate Maven commands to a worker subagent using
>   `.codex/agents/maven-command-runner.md`.
> - Claude: use `.claude/agents/maven-command-runner.md`.
