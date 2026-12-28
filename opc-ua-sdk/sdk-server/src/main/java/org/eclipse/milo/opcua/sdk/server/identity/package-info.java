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
 * Server-side validation of user identity tokens during ActivateSession.
 *
 * <p>Identity validators are the boundary between OPC UA token parsing and application-specific
 * authentication. The SDK decodes the incoming token, selects the matching {@code UserTokenPolicy}
 * from the request endpoint, and then calls the validator for that token type. Validators return an
 * {@link org.eclipse.milo.opcua.sdk.server.identity.Identity} when authentication succeeds and
 * throw a service-level error when the token is malformed, uses the wrong policy, or fails
 * authentication.
 *
 * <p>On every activation the server passes the requesting endpoint and SecureChannel configuration
 * to the validator as an {@link org.eclipse.milo.opcua.sdk.server.identity.IdentityTokenChannel}.
 * Use that argument for endpoint restrictions and token protection. During reactivation, Session
 * accessors still describe the committed channel, including during access checks triggered by the
 * validator. A failed activation leaves that channel in place.
 *
 * <p>The {@link org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator} interface defaults to
 * calling the four-argument method. Validators that delegate should forward all five arguments, as
 * {@link org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator} does.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.identity.AbstractIdentityValidator} dispatches to the
 * protected hook for the token type. Each hook receives the requesting channel. Pass it to {@code
 * super} to run the built-in checks against that channel. Direct calls to the four-argument method
 * use the Session's current endpoint and security configuration.
 *
 * <h2>Username-token protection</h2>
 *
 * <p>Username tokens can be sent in three forms: unencrypted for a {@code None} user-token policy,
 * RSA-encrypted with the endpoint certificate for legacy policies, or protected with the enhanced
 * ECC/RSA-DH session ephemeral key negotiated in CreateSession. The username validator owns the
 * common token validation, nonce check, size limits, and decryption path before handing the
 * resulting username and password to the application-specific authentication method. On both
 * encrypted paths, decryption, validation, password-limit, and credential failures return a uniform
 * {@code Bad_IdentityTokenInvalid} without a client-visible cause (with underlying details logged
 * at debug), whereas unencrypted username tokens return {@code Bad_UserAccessDenied} when
 * application authentication rejects the credentials.
 *
 * <p>An ephemeral key is good for one token. The server clears it when the validator returns,
 * whether the token was accepted or not, so every username validator of a {@link
 * org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator} can decrypt the same token.
 *
 * <h2>Certificate-token signatures</h2>
 *
 * <p>A certificate token's advertised policy selects the user signature algorithm. Its public-key
 * algorithm may differ from the SecureChannel's algorithm. The X.509 validator verifies that
 * signature before calling application authentication; the channel restrictions for encrypted
 * username or issued-token secrets do not apply to certificate tokens.
 *
 * <p>Legacy RSA username-token decryption uses the shared stack {@link
 * org.eclipse.milo.opcua.stack.core.util.CipherFactory}. The selected token policy supplies
 * explicit OAEP parameters, independently of the channel's policy and the configured JCA provider's
 * defaults. Ciphertexts must be a positive multiple of the asymmetric cipher block size, and all
 * padding bytes after the decrypted secret and ServerNonce must be zero.
 *
 * <h2>Repeated failed logins</h2>
 *
 * <p>The server counts the tokens each client presents that the validator does not accept, whatever
 * the reason, and stops calling the validator for a client that has presented too many. {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits#getMaxFailedLoginsPerClient()} sets the
 * limit. Anonymous tokens are not counted. A validator that fails because it cannot reach its user
 * database counts as well, so a client may have to wait for up to one window after the database is
 * back. A validator that needs more than this, such as locking a user account, keeps that state
 * itself.
 *
 * <h2>Extension guidance</h2>
 *
 * <p>Applications usually extend the abstract validators and implement only the final credential
 * check. Keep token decoding, nonce validation, and cryptographic policy checks in this package so
 * authentication implementations receive already-validated credentials instead of protocol wire
 * formats.
 */
package org.eclipse.milo.opcua.sdk.server.identity;
