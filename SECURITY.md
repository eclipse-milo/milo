# Security Policy

## Supported Versions

Eclipse Milo `1.2.x` receives security fixes. `1.1.x` and earlier are end-of-life.

## Reporting a Vulnerability

**Do not open a public issue.** Report suspected vulnerabilities privately to [security@eclipse-foundation.org](mailto:security@eclipse-foundation.org) or via the [Eclipse Foundation Security Policy](https://www.eclipse.org/security/). GitHub private reporting is disabled because the Eclipse Foundation is our CVE Numbering Authority (CNA) and makes final CVE determinations.

Include the Milo version, relevant configuration, impact, and steps to reproduce. **If an issue is not listed below or you are unsure, report it privately first.**

## Triage Criteria

Milo is an OPC UA stack and SDK library; security depends on how the application configures it. These criteria apply to supported, published Milo artifacts:

| Area | Qualifies for a CVE | Not a CVE |
| --- | --- | --- |
| **Server DoS** | A Milo flaw triggered before Session activation that disrupts service beyond the caller's connection (JVM-wide OOM, crash, or starvation) | Requires an activated Session (even if it crashes the JVM), relies on loopback bypassing default connection limits, stays isolated to one connection, or is ordinary load within limits |
| **Authentication & crypto** | Bypasses enabled authentication, signing, encryption, or certificate validation | The check was disabled, misconfigured, or uses a deprecated security policy |
| **Authorization & isolation** | Bypasses explicitly configured access controls (`AccessController`, `RolePermissions`, `UserAccessLevel`, `UserExecutable`, `AccessRestrictions`) or accesses or interferes with another Session | Permissive defaults or a missing `RoleMapper` |
| **Client** | A server bypasses the client's enabled server-certificate, endpoint, or crypto validation, or disrupts the client beyond that connection during discovery or handshake before trust is established | A server crashes or exhausts the client after it is trusted, or after connecting with validation disabled |
| **Code execution & disclosure** | Remote code execution through a Milo flaw, or pre-authentication disclosure of non-discovery data | Standard OPC UA discovery metadata, or attacks requiring malicious in-process code |

Two OPC UA boundaries apply:

- **Discovery is pre-authentication.** Servers accept `SecurityPolicy.None` channels for discovery (`GetEndpoints`) even without a `None` endpoint. That channel is by design, not a vulnerability, but a DoS or disclosure flaw reachable through it qualifies.
- **Anonymous Sessions are post-Session.** Allowing Anonymous Sessions is an application choice, not pre-authentication. Bypassing an Anonymous role's explicitly configured access controls still qualifies under Authorization.

Also not CVEs:

- Insecure configuration, disabled limits, or demonstration code copied from `milo-examples`
- Issues limited to `milo-examples/*`, `*-testing`, or unpublished or incubating modules
- Spec deviations without security impact, hardening suggestions without a concrete attack, or dependency alerts with no exploitable path through Milo
- Attacks requiring an already compromised host, private key, or process

Report regular Milo bugs in [GitHub Issues](https://github.com/eclipse-milo/milo/issues).
