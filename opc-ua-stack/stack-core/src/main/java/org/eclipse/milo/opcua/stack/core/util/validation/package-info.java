/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Builds trusted certificate paths and applies OPC UA certificate validation rules for the default
 * client and server certificate validators.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil} first
 * builds a path from the presented chain and trust-list certificates, then validates that path
 * against the supplied CRLs and validation checks. Path construction establishes trust and
 * signature chaining; the usage checker and the JDK's PKIX revocation checker enforce the remaining
 * certificate rules.
 *
 * <p><b>Issuers.</b> A certificate from the trust list or the issuer list can issue other
 * certificates in a path only when its BasicConstraints extension asserts cA (RFC 5280 §4.2.1.9,
 * OPC 10000-6 §6.2.4). The KeyUsage keyCertSign bit alone does not qualify it. OPC UA self-signed
 * application certificates normally set keyCertSign without cA. Older applications also set cA.
 * Either kind can anchor its own path as a directly trusted end entity.
 *
 * <p>Application certificates must identify the application with a URI subject alternative name and
 * permit digitalSignature (OPC 10000-6 §6.2.2). Some CA certificates also contain a URI. To
 * distinguish them, Milo allows a certificate with a URI to issue other certificates by default
 * only if KeyUsage includes keyCertSign and excludes digitalSignature. This applies to every CA
 * certificate on a built path (both roots and intermediates), whether from either local list or
 * from the peer, including during a dated retry. Self-signed presented certificates are excluded
 * from the intermediate pool, and a peer-supplied root is not accepted if it shares the subject and
 * public key of a different certificate in the trust list. An operator can approve the exact
 * certificate of a known CA that permits digitalSignature or omits KeyUsage. Approval leaves the
 * other issuer requirements and the trust decision intact.
 *
 * <p><b>Path length.</b> The JDK checks the BasicConstraints of intermediate CAs but treats a root
 * as an input to path validation (RFC 5280 §6.1). Milo applies the root's {@code pathLenConstraint}
 * to the path the JDK built, regardless of where the root came from. Only non-self-issued
 * intermediate CAs count. If the path is too long, Milo asks the builder to search again with the
 * root limits in force, so it can find a shorter path to the same root or use another root. The
 * same rule applies when diagnosing an end-entity validity error.
 *
 * <p><b>Limits.</b> A peer's chain is processed before the peer is authenticated, on the channel's
 * event loop, and even when the trust list is empty. For some chains the JDK's work grows much
 * faster than their size: oversized or unsupported public keys, CAs that can follow each other in
 * any order, repeated or mapped certificate policies, and name constraints. {@code
 * PresentedChainLimits} therefore checks the presented chain's public keys and extensions before
 * any path is built, presented intermediates are reduced to a single verified issuer chain before
 * PKIX path building, and {@code CandidateLimitChecker} bounds the candidate certificates, final
 * verification steps, and chain-ordering signature checks across all builds of one validation,
 * retries and the dated build included. Exceeding a limit ends the validation with {@code
 * Bad_SecurityChecksFailed}. Certificates in the trust or issuer list are exempt from the
 * presented-chain limits, also when the peer presents them, but they count toward path-building
 * limits unless they are trust anchors. CRLs are not limited. Policy mappings are inhibited in both
 * steps, which RFC 5280 §6.1.1 (e) leaves to the relying party.
 *
 * <p>The default validators run both steps on one trust-list snapshot, and their {@code
 * validateCertificateChainAndGetPath} methods return the path and trust anchor that passed. A
 * caller that needs the accepted anchor should use that result rather than build the path again: a
 * second build can choose a different anchor when more than one trusted certificate can complete
 * the chain.
 *
 * <p><b>Revocation.</b> CRL evaluation is delegated to the JDK's PKIX revocation checker,
 * configured to use CRLs only. Milo supplies the trust list's CRLs and never uses OCSP; the checker
 * is isolated from the JVM-wide {@code ocsp.*} security properties that other components may set.
 * Before validation, CRLs are matched to signing keys in the selected path so same-named CAs can
 * coexist in a trust list. A revocation established by an applicable CRL is always enforced. {@link
 * org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck#REVOCATION_LISTS} decides what
 * happens when status cannot be established: when present, the path is rejected; when absent, the
 * unknown status is tolerated and the reason is logged. Expired, not yet valid, or wrongly signed
 * CRLs never establish a status. A directly trusted self-signed certificate has no issuer and needs
 * no CRL in either mode.
 *
 * <p>By default the trust list is the only source of CRLs. The JDK checker tries a certificate's
 * CRL distribution points whenever the CRLs it was given do not settle the status, and that cannot
 * be turned off for an explicitly configured checker ({@code com.sun.security.enableCRLDP} does not
 * apply). With {@code REVOCATION_LISTS} absent, Milo therefore checks one certificate at a time and
 * calls the JDK checker only when the trust list has a current CRL from the certificate's issuer.
 * Otherwise the status is unknown, and nothing is retrieved. A retrieval is still possible when the
 * JDK checker finds that such a CRL does not cover the certificate, for example because the CRL is
 * limited to some revocation reasons.
 *
 * <p>With {@code REVOCATION_LISTS} present, an unknown status fails validation, so the JDK checker
 * may retrieve a missing CRL first. That retrieval runs on the validating thread and waits up to
 * {@code com.sun.security.crl.timeout} plus {@code com.sun.security.crl.readtimeout} (15 seconds
 * each by default) per distribution point when the host is unreachable. Secure channel and session
 * validation run on the channel's event loop, so an unreachable distribution point stalls every
 * channel on that loop for the duration. Supplying complete CRLs through the trust list avoids the
 * retrieval entirely.
 *
 * <p><b>Roots from the peer.</b> OPC 10000-4 §6.1.3 lets the certificates needed to determine trust
 * be stored locally or provided with the application certificate. When no path to a root in the
 * trust or issuer list can be built, or the path built has no trusted certificate on it, {@code
 * buildTrustedCertPath} builds it again with the presented chain's own self-signed root (the
 * certificate itself when self-signed, or the last CA certificate in a multi-certificate chain) as
 * the trust anchor. The trust and issuer lists still supply path candidates. In a multi-certificate
 * chain the root must satisfy the issuer rules above and assert keyCertSign when it has a KeyUsage
 * extension. The peer's root completes the path. Like any other path, this one is accepted only
 * when a trusted certificate, such as the end-entity certificate or an intermediate CA, is on it,
 * and only then does it replace an untrusted path to a root from either list. The JDK builder
 * returns the first path it completes, so such an untrusted path can hide a trusted one: an
 * issuer-list certificate with the same subject and key as a trusted intermediate CA, but another
 * issuer, leads the builder past the trusted intermediate to a root from the issuer list. The
 * accepted path is validated like any other, so revocation, validity, and usage checks apply to
 * every certificate on it, and {@link
 * org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck#VALIDITY} governs the peer's
 * root as it governs any trust anchor.
 *
 * <p><b>Validity.</b> Suppressing {@link
 * org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck#VALIDITY} affects only the
 * trust anchor, which Milo checks itself. The JDK enforces the validity period of every certificate
 * inside a path while building it, so an expired CA-issued certificate is rejected before
 * validation checks are consulted. The builder drops such a certificate without saying why, which
 * makes a trusted chain with an expired end-entity certificate fail like an untrusted one. To tell
 * them apart, {@code buildTrustedCertPath} builds the path again at a time inside the end-entity
 * certificate's validity period, with the same roots as before, the peer's own included, and
 * reports {@code Bad_CertificateTimeInvalid} only if that path contains a trusted certificate. The
 * second build diagnoses the failure and never accepts the chain. It runs only when the end-entity
 * certificate is outside its validity period. A chain whose end-entity certificate is valid but
 * whose CA is not still reports {@code Bad_SecurityChecksFailed}, unless that CA is a root that
 * issued the end-entity certificate directly: the builder leaves the dates of such a root alone, so
 * {@code VALIDITY} decides whether it is rejected. A chain whose CAs, the trust anchor included,
 * are not valid at the time the second build uses also keeps its original failure. Accepting a
 * CA-issued certificate outside its validity period would require a Milo-owned path validator,
 * which this package deliberately does not provide.
 *
 * <p><b>Status codes.</b> A complete, validly signed path with no trusted certificate on it,
 * whether a root from the issuer list or the peer's own root anchors it, reports {@code
 * Bad_CertificateUntrusted}. When no path can be built, {@code buildTrustedCertPath} classifies the
 * failure before it reports it. It looks for each certificate's issuer, starting at the end entity,
 * among the presented chain, the trusted certificates, and the issuer certificates. A certificate
 * counts as the issuer when its subject name equals the issuer name and, when both certificates
 * carry key identifiers, its subject key identifier equals the authority key identifier. Validity
 * and CA flags play no part in this search. A self-issued certificate, whose subject and issuer
 * names are equal, ends it, unless it is a CA key rollover certificate: one whose authority key
 * identifier names another key and whose own key rejects its signature. A rollover certificate's
 * issuer is looked up like any other. When no root can be reached because an issuer is available
 * nowhere, it reports {@code Bad_CertificateChainIncomplete} and names that issuer in the message.
 * When the second build described under Validity finds a trusted path, it reports {@code
 * Bad_CertificateTimeInvalid}. All other path-building failures, such as an invalid signature, an
 * expired intermediate CA, or a path that exceeds the root's limit, report {@code
 * Bad_SecurityChecksFailed}. All but {@code Bad_CertificateUntrusted} keep the original security
 * exception as their cause. {@link
 * org.eclipse.milo.opcua.stack.core.security.DefaultServerCertificateValidator} masks every other
 * path-building failure, including {@code Bad_CertificateUntrusted} and {@code
 * Bad_CertificateChainIncomplete}, to {@code Bad_SecurityChecksFailed}; trust is established before
 * {@code Bad_CertificateTimeInvalid} is reported, so it passes through. Part 4 §6.1.3 puts the
 * Security Policy Check before the Validity Period check, so before either validator reports {@code
 * Bad_CertificateTimeInvalid} for a given security policy profile, it checks that the end-entity
 * certificate's key suits that profile. The client reports a failure of that check, and the server
 * masks it. The presented chain contains candidates, so an expired or not-yet-valid certificate in
 * that list does not establish why path construction failed. Specific validity errors are reported
 * only for certificates in a trusted path.
 *
 * <p>Signature verification uses Bouncy Castle for Brainpool keys that the default JCA providers
 * cannot handle. CRL selection and path validation must use compatible providers so a provider
 * limitation cannot discard revocation information.
 */
package org.eclipse.milo.opcua.stack.core.util.validation;
