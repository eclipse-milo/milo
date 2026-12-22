/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultDiscoveryServiceSet;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.TrustListManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

public class EndpointConfigTest {

  private static KeyPair rsaKeyPair;
  private static CertificateMaterial nistP256Cert;
  private static CertificateMaterial nistP384Cert;
  private static CertificateMaterial ed25519Cert;
  private static CertificateMaterial ed448Cert;

  @BeforeAll
  static void setUpKeyPairs() throws Exception {
    rsaKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    nistP256Cert =
        eccCertificate(
            NodeIds.EccNistP256ApplicationCertificateType,
            SelfSignedCertificateGenerator.generateNistP256KeyPair(),
            "ecc-nist");
    nistP384Cert =
        eccCertificate(
            NodeIds.EccNistP384ApplicationCertificateType,
            SelfSignedCertificateGenerator.generateNistP384KeyPair(),
            "ecc-nistp384");
    ed25519Cert =
        eccCertificate(
            NodeIds.EccCurve25519ApplicationCertificateType,
            SelfSignedCertificateGenerator.generateEd25519KeyPair(),
            "ecc-curve25519");
    ed448Cert =
        eccCertificate(
            NodeIds.EccCurve448ApplicationCertificateType,
            SelfSignedCertificateGenerator.generateEd448KeyPair(),
            "ecc-curve448");
  }

  @Test
  public void securityMismatchThrows() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            // mismatch between securityPolicy and securityMode
            EndpointConfig.newBuilder()
                .setSecurityPolicy(SecurityPolicy.Basic128Rsa15)
                .setSecurityMode(MessageSecurityMode.None)
                .build());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            // mismatch between securityPolicy and securityMode
            EndpointConfig.newBuilder()
                .setSecurityPolicy(SecurityPolicy.None)
                .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
                .build());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            // secured endpoints require Sign or SignAndEncrypt
            EndpointConfig.newBuilder()
                .setSecurityPolicy(SecurityPolicy.Basic128Rsa15)
                .setSecurityMode(MessageSecurityMode.Invalid)
                .build());
  }

  @Test
  public void unsupportedTransportThrows() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            EndpointConfig.newBuilder().setTransportProfile(TransportProfile.HTTPS_UAXML).build());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            EndpointConfig.newBuilder().setTransportProfile(TransportProfile.HTTPS_UAJSON).build());

    assertThrows(
        IllegalArgumentException.class,
        () -> EndpointConfig.newBuilder().setTransportProfile(TransportProfile.WSS_UAJSON).build());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            EndpointConfig.newBuilder()
                .setTransportProfile(TransportProfile.WSS_UASC_UABINARY)
                .build());
  }

  // Discovery clients must see the concrete certificate selected from the managed identity set.
  @Test
  public void endpointCertificateConfigSelectsAdvertisedCertificate() throws Exception {
    CertificateMaterial certificate = rsaCertificate("selected");
    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                certificate));

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setEndpointCertificateConfig(
                EndpointCertificateConfig.newBuilder()
                    .setCertificateTypeId(NodeIds.RsaSha256ApplicationCertificateType)
                    .build())
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(endpoint), certificateManager);

    EndpointDescription description =
        server.getApplicationContext().getEndpointDescriptions().get(0);

    assertArrayEquals(
        certificate.certificate().getEncoded(), description.getServerCertificate().bytesOrEmpty());
  }

  // An implicit managed certificate request is constrained to the DefaultApplicationGroup instead
  // of selecting a compatible identity from an unrelated group.
  @Test
  public void secureEndpointDefaultsToManagedDefaultApplicationGroup() throws Exception {
    CertificateMaterial other = rsaCertificate("other");
    CertificateMaterial defaultApplication = rsaCertificate("default-application");
    CertificateManager certificateManager =
        manager(
            group(new NodeId(2, "other-group"), other),
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                defaultApplication));

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    EndpointDescription description =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0);

    assertArrayEquals(
        defaultApplication.certificate().getEncoded(),
        description.getServerCertificate().bytesOrEmpty());
  }

  // Part 4 §5.7.3.1 encrypts username and issued-token secrets using the certificate advertised by
  // a None endpoint. Selection must use the effective token policy profile, not
  // SecurityPolicy.None.
  @ParameterizedTest
  @EnumSource(
      value = UserTokenType.class,
      names = {"UserName", "IssuedToken"})
  public void encryptedUserTokenOnNoneEndpointUsesManagedCertificate(UserTokenType tokenType)
      throws Exception {
    CertificateMaterial rsaMin =
        rsaCertificate(NodeIds.RsaMinApplicationCertificateType, "rsa-min");
    CertificateMaterial rsaSha256 = rsaCertificate("rsa-sha256");
    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                rsaMin,
                rsaSha256));
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "encrypted", tokenType, null, null, SecurityPolicy.Basic256Sha256.getUri());
    EndpointConfig endpoint = EndpointConfig.newBuilder().addTokenPolicy(tokenPolicy).build();

    EndpointDescription description =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0);

    assertArrayEquals(
        rsaSha256.certificate().getEncoded(), description.getServerCertificate().bytesOrEmpty());
  }

  // Enhanced token secrets cannot run on a None channel. They must not prevent a later usable RSA
  // token policy from selecting the certificate that clients need for legacy secret encryption.
  @Test
  public void noneEndpointSkipsEnhancedTokenPolicyWhenSelectingCertificate() throws Exception {
    CertificateMaterial rsaCertificate = rsaCertificate("rsa");
    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                rsaCertificate));
    UserTokenPolicy enhancedPolicy =
        new UserTokenPolicy(
            "enhanced",
            UserTokenType.UserName,
            null,
            null,
            SecurityPolicy.ECC_nistP256_AesGcm.getUri());
    UserTokenPolicy rsaPolicy =
        new UserTokenPolicy(
            "rsa", UserTokenType.UserName, null, null, SecurityPolicy.Basic256Sha256.getUri());
    EndpointConfig endpoint =
        EndpointConfig.newBuilder().addTokenPolicies(enhancedPolicy, rsaPolicy).build();

    EndpointDescription description =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0);

    assertArrayEquals(
        rsaCertificate.certificate().getEncoded(),
        description.getServerCertificate().bytesOrEmpty());
  }

  // One advertised certificate only needs to support a usable token policy. Selection must keep
  // trying when the available identity is incompatible with an earlier legacy policy.
  @Test
  public void noneEndpointTriesEachLegacyTokenPolicyWhenSelectingCertificate() throws Exception {
    CertificateMaterial rsaMin =
        rsaCertificate(NodeIds.RsaMinApplicationCertificateType, "rsa-min");
    CertificateManager certificateManager =
        manager(
            group(NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup, rsaMin));
    UserTokenPolicy rsaSha256Policy =
        new UserTokenPolicy(
            "rsa-sha256",
            UserTokenType.UserName,
            null,
            null,
            SecurityPolicy.Basic256Sha256.getUri());
    UserTokenPolicy rsaMinPolicy =
        new UserTokenPolicy(
            "rsa-min", UserTokenType.UserName, null, null, SecurityPolicy.Basic128Rsa15.getUri());
    EndpointConfig endpoint =
        EndpointConfig.newBuilder().addTokenPolicies(rsaSha256Policy, rsaMinPolicy).build();

    EndpointDescription description =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0);

    assertArrayEquals(
        rsaMin.certificate().getEncoded(), description.getServerCertificate().bytesOrEmpty());
  }

  // Anonymous access over a None endpoint needs no certificate and must remain certificate-free
  // even when the server has a managed application identity.
  @Test
  public void anonymousNoneEndpointRemainsCertificateFree() throws Exception {
    CertificateMaterial managed = rsaCertificate("managed");
    CertificateManager certificateManager =
        manager(
            group(NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup, managed));
    EndpointConfig endpoint = EndpointConfig.newBuilder().build();

    EndpointDescription description =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0);

    assertTrue(description.getServerCertificate().isNullOrEmpty());
  }

  // Before implicit selection existed, a None endpoint with an encrypted user token policy was
  // advertised without a certificate. A server with no usable managed identity must keep that
  // behavior so anonymous access still works, instead of losing the endpoint entirely.
  @Test
  public void encryptedUserTokenOnNoneEndpointWithoutIdentityStaysAdvertised() throws Exception {
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "encrypted",
            UserTokenType.UserName,
            null,
            null,
            SecurityPolicy.Basic256Sha256.getUri());
    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .addTokenPolicy(EndpointConfig.Builder.USER_TOKEN_POLICY_ANONYMOUS)
            .addTokenPolicy(tokenPolicy)
            .build();

    List<EndpointDescription> descriptions =
        server(Set.of(endpoint), manager()).getApplicationContext().getEndpointDescriptions();

    assertEquals(1, descriptions.size());
    assertTrue(descriptions.get(0).getServerCertificate().isNullOrEmpty());
  }

  // A token policy with an unrecognized security policy URI cannot drive certificate selection.
  // It must not cause the endpoint, and its other token policies, to be omitted.
  @Test
  public void unknownTokenSecurityPolicyDoesNotOmitNoneEndpoint() throws Exception {
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "custom", UserTokenType.UserName, null, null, "http://example.com/UA/SecurityPolicy#X");
    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .addTokenPolicy(EndpointConfig.Builder.USER_TOKEN_POLICY_ANONYMOUS)
            .addTokenPolicy(tokenPolicy)
            .build();

    List<EndpointDescription> descriptions =
        server(Set.of(endpoint), manager()).getApplicationContext().getEndpointDescriptions();

    assertEquals(1, descriptions.size());
  }

  // A fixed certificate remains authoritative on a None endpoint that encrypts user tokens, which
  // preserves the legacy configuration path when a manager contains a different identity.
  @Test
  public void encryptedUserTokenOnNoneEndpointPreservesFixedCertificate() throws Exception {
    CertificateMaterial fixed = rsaCertificate("fixed");
    CertificateMaterial managed = rsaCertificate("managed");
    CertificateManager certificateManager =
        manager(
            group(NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup, fixed),
            group(new NodeId(2, "other-group"), managed));
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "username", UserTokenType.UserName, null, null, SecurityPolicy.Basic256Sha256.getUri());
    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(fixed.certificate())
            .addTokenPolicy(tokenPolicy)
            .build();

    EndpointDescription description =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0);

    assertArrayEquals(
        fixed.certificate().getEncoded(), description.getServerCertificate().bytesOrEmpty());
    assertTrue(
        certificateManager.getKeyPair(CertificateUtil.thumbprint(fixed.certificate())).isPresent());
  }

  // An explicit selection request constrains a fixed certificate on a None endpoint just as it
  // does on a secure endpoint. The server must omit the endpoint instead of silently replacing the
  // pinned certificate with another group's identity.
  @Test
  public void certificateConfigConstrainsFixedCertificateOnNoneEndpoint() throws Exception {
    CertificateMaterial fixed = rsaCertificate("fixed");
    CertificateMaterial managed = rsaCertificate("managed");
    CertificateManager certificateManager =
        manager(
            group(new NodeId(2, "fixed-group"), fixed),
            group(NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup, managed));
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "username", UserTokenType.UserName, null, null, SecurityPolicy.Basic256Sha256.getUri());
    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(fixed.certificate())
            .setEndpointCertificateConfig(EndpointCertificateConfig.newBuilder().build())
            .addTokenPolicy(tokenPolicy)
            .build();

    List<EndpointDescription> descriptions =
        server(Set.of(endpoint), certificateManager)
            .getApplicationContext()
            .getEndpointDescriptions();

    assertTrue(descriptions.isEmpty());
  }

  // Legacy fixed-certificate endpoints remain authoritative even when other managed identities
  // exist.
  @Test
  public void legacyFixedCertificateIsNotReplacedByAnotherManagedIdentity() throws Exception {
    CertificateMaterial fixed = rsaCertificate("fixed");
    CertificateMaterial managed = rsaCertificate("managed");
    CertificateManager certificateManager =
        manager(
            group(NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup, managed));

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(fixed.certificate())
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(endpoint), certificateManager);

    EndpointDescription description =
        server.getApplicationContext().getEndpointDescriptions().get(0);

    assertArrayEquals(
        fixed.certificate().getEncoded(), description.getServerCertificate().bytesOrEmpty());
  }

  // The legacy fixed-certificate API advertises the certificate verbatim, so an enhanced ECC policy
  // paired with an RSA fixed certificate must be omitted: the public-key families are incompatible
  // and the endpoint could never complete a handshake.
  @Test
  public void legacyFixedRsaCertificateWithEnhancedEccPolicyIsOmitted() throws Exception {
    CertificateMaterial certificate = rsaCertificate("rsa-fixed");
    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                certificate));

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(certificate.certificate())
            .setSecurityPolicy(SecurityPolicy.ECC_nistP256_AesGcm)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(endpoint), certificateManager);

    assertEquals(0, server.getApplicationContext().getEndpointDescriptions().size());
  }

  // The ApplicationDescription embedded in every advertised EndpointDescription derives its
  // discoveryUrls from endpoints that actually resolved, not from raw config. An ECC endpoint that
  // is omitted from advertisement must not leak its endpoint URL into the embedded discoveryUrls,
  // and the embedded ApplicationDescription must agree with what GetEndpoints reports.
  @Test
  public void omittedEndpointDoesNotLeakDiscoveryUrlIntoApplicationDescription() throws Exception {
    CertificateMaterial rsaCertificate = rsaCertificate("rsa-only");
    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                rsaCertificate));

    // Resolvable: RSA policy with a managed RSA identity available.
    EndpointConfig resolvableEndpoint =
        EndpointConfig.newBuilder()
            .setPath("/secure")
            .setEndpointCertificateConfig(
                EndpointCertificateConfig.newBuilder()
                    .setCertificateTypeId(NodeIds.RsaSha256ApplicationCertificateType)
                    .build())
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    // Unsatisfiable: an ECC certificate type is requested but the manager only has RSA, so this
    // endpoint is omitted from advertisement.
    EndpointConfig omittedEndpoint =
        EndpointConfig.newBuilder()
            .setPath("/ecc")
            .setEndpointCertificateConfig(
                EndpointCertificateConfig.newBuilder()
                    .setCertificateTypeId(NodeIds.EccNistP256ApplicationCertificateType)
                    .build())
            .setSecurityPolicy(SecurityPolicy.ECC_nistP256_AesGcm)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(resolvableEndpoint, omittedEndpoint), certificateManager);

    List<EndpointDescription> descriptions =
        server.getApplicationContext().getEndpointDescriptions();

    // Only the resolvable endpoint is advertised.
    assertEquals(1, descriptions.size());
    assertEquals(resolvableEndpoint.getEndpointUrl(), descriptions.get(0).getEndpointUrl());

    // The embedded ApplicationDescription discoveryUrls must contain the resolved endpoint's URL
    // and must NOT contain the omitted endpoint's phantom URL.
    String[] embeddedDiscoveryUrls = descriptions.get(0).getServer().getDiscoveryUrls();
    assertNotNull(embeddedDiscoveryUrls);
    List<String> embeddedDiscoveryUrlList = List.of(embeddedDiscoveryUrls);
    assertTrue(embeddedDiscoveryUrlList.contains(resolvableEndpoint.getEndpointUrl()));
    assertFalse(embeddedDiscoveryUrlList.contains(omittedEndpoint.getEndpointUrl()));

    // GetEndpoints must agree with the embedded ApplicationDescription: it returns only the
    // resolved endpoint, and its embedded ApplicationDescription carries the same discoveryUrls.
    DefaultDiscoveryServiceSet discoveryServiceSet = new DefaultDiscoveryServiceSet(server);
    GetEndpointsResponse response =
        discoveryServiceSet.onGetEndpoints(
            null,
            new GetEndpointsRequest(
                requestHeader(), resolvableEndpoint.getEndpointUrl(), null, null));

    EndpointDescription[] returned = Objects.requireNonNull(response.getEndpoints());
    assertEquals(1, returned.length);
    assertEquals(resolvableEndpoint.getEndpointUrl(), returned[0].getEndpointUrl());
    assertArrayEquals(embeddedDiscoveryUrls, returned[0].getServer().getDiscoveryUrls());
  }

  // A compatible EC fixed certificate paired with the matching enhanced ECC policy stays
  // advertised, confirming the omission only targets incompatible certificate families.
  @Test
  public void legacyFixedEccCertificateWithEnhancedEccPolicyIsAdvertised() throws Exception {
    CertificateMaterial certificate = nistP256Certificate();
    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                certificate));

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(certificate.certificate())
            .setSecurityPolicy(SecurityPolicy.ECC_nistP256_AesGcm)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(endpoint), certificateManager);

    List<EndpointDescription> descriptions =
        server.getApplicationContext().getEndpointDescriptions();

    assertEquals(1, descriptions.size());
    assertArrayEquals(
        certificate.certificate().getEncoded(),
        descriptions.get(0).getServerCertificate().bytesOrEmpty());
  }

  // Current ECC endpoints (both Sign and SignAndEncrypt) are advertised when the server can pair
  // each policy with a matching local application certificate identity.
  @Test
  public void currentEccEndpointsAreAdvertisedWithCompatibleIdentities() throws Exception {
    List<EndpointExpectation> expectations =
        List.of(
            endpointExpectation(
                SecurityPolicy.ECC_nistP256_AesGcm,
                NodeIds.EccNistP256ApplicationCertificateType,
                nistP256Cert),
            endpointExpectation(
                SecurityPolicy.ECC_nistP256_ChaChaPoly,
                NodeIds.EccNistP256ApplicationCertificateType,
                nistP256Cert),
            endpointExpectation(
                SecurityPolicy.ECC_nistP384_AesGcm,
                NodeIds.EccNistP384ApplicationCertificateType,
                nistP384Cert),
            endpointExpectation(
                SecurityPolicy.ECC_nistP384_ChaChaPoly,
                NodeIds.EccNistP384ApplicationCertificateType,
                nistP384Cert),
            endpointExpectation(
                SecurityPolicy.ECC_curve25519_AesGcm,
                NodeIds.EccCurve25519ApplicationCertificateType,
                ed25519Cert),
            endpointExpectation(
                SecurityPolicy.ECC_curve25519_ChaChaPoly,
                NodeIds.EccCurve25519ApplicationCertificateType,
                ed25519Cert),
            endpointExpectation(
                SecurityPolicy.ECC_curve448_AesGcm,
                NodeIds.EccCurve448ApplicationCertificateType,
                ed448Cert),
            endpointExpectation(
                SecurityPolicy.ECC_curve448_ChaChaPoly,
                NodeIds.EccCurve448ApplicationCertificateType,
                ed448Cert));

    assertEndpointsAdvertised(expectations, nistP256Cert, nistP384Cert, ed25519Cert, ed448Cert);
  }

  // A client that chooses a user token policy the server cannot run fails to activate its session.
  // If no policy remains, the whole endpoint must go: an empty list does not tell the client that.
  // Only the Maven profile "without-bouncy-castle" runs this test.
  @Test
  @EnabledIfSystemProperty(named = "milo.test.withoutBouncyCastle", matches = "true")
  public void userTokenPolicyThatNeedsBouncyCastleIsOmitted() throws Exception {
    UserTokenPolicy brainpoolPolicy =
        new UserTokenPolicy(
            "username",
            UserTokenType.UserName,
            null,
            null,
            SecurityPolicy.ECC_brainpoolP256r1_AesGcm.getUri());
    EndpointConfig withAnonymous =
        EndpointConfig.newBuilder()
            .setPath("/with-anonymous")
            .addTokenPolicies(EndpointConfig.Builder.USER_TOKEN_POLICY_ANONYMOUS, brainpoolPolicy)
            .build();
    EndpointConfig brainpoolOnly =
        EndpointConfig.newBuilder()
            .setPath("/brainpool-only")
            .addTokenPolicy(brainpoolPolicy)
            .build();

    List<EndpointDescription> descriptions =
        server(Set.of(withAnonymous, brainpoolOnly), manager())
            .getApplicationContext()
            .getEndpointDescriptions();

    assertEquals(1, descriptions.size());
    assertEquals(withAnonymous.getEndpointUrl(), descriptions.get(0).getEndpointUrl());

    List<UserTokenType> tokenTypes =
        Stream.of(descriptions.get(0).getUserIdentityTokens())
            .map(UserTokenPolicy::getTokenType)
            .toList();

    assertEquals(List.of(UserTokenType.Anonymous), tokenTypes);
  }

  // The Brainpool policies follow the same rules, but only Bouncy Castle can run them.
  @Test
  @Tag("bouncy-castle")
  public void brainpoolEndpointsAreAdvertisedWithCompatibleIdentities() throws Exception {
    CertificateMaterial brainpoolP256Cert =
        eccCertificate(
            NodeIds.EccBrainpoolP256r1ApplicationCertificateType,
            SelfSignedCertificateGenerator.generateBrainpoolP256r1KeyPair(),
            "ecc-brainpoolp256");
    CertificateMaterial brainpoolP384Cert =
        eccCertificate(
            NodeIds.EccBrainpoolP384r1ApplicationCertificateType,
            SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair(),
            "ecc-brainpoolp384");

    List<EndpointExpectation> expectations =
        List.of(
            endpointExpectation(
                SecurityPolicy.ECC_brainpoolP256r1_AesGcm,
                NodeIds.EccBrainpoolP256r1ApplicationCertificateType,
                brainpoolP256Cert),
            endpointExpectation(
                SecurityPolicy.ECC_brainpoolP256r1_ChaChaPoly,
                NodeIds.EccBrainpoolP256r1ApplicationCertificateType,
                brainpoolP256Cert),
            endpointExpectation(
                SecurityPolicy.ECC_brainpoolP384r1_AesGcm,
                NodeIds.EccBrainpoolP384r1ApplicationCertificateType,
                brainpoolP384Cert),
            endpointExpectation(
                SecurityPolicy.ECC_brainpoolP384r1_ChaChaPoly,
                NodeIds.EccBrainpoolP384r1ApplicationCertificateType,
                brainpoolP384Cert));

    assertEndpointsAdvertised(expectations, brainpoolP256Cert, brainpoolP384Cert);
  }

  // RSA-DH endpoints (both Sign and SignAndEncrypt) use RSA application identities even though
  // their SecureChannel key agreement uses finite-field DH.
  @Test
  public void rsaDhEndpointsAreAdvertisedWithCompatibleIdentities() throws Exception {
    CertificateMaterial rsaCert = rsaCertificate("rsa-dh");

    List<EndpointExpectation> expectations =
        List.of(
            endpointExpectation(
                SecurityPolicy.RSA_DH_AesGcm, NodeIds.RsaSha256ApplicationCertificateType, rsaCert),
            endpointExpectation(
                SecurityPolicy.RSA_DH_ChaChaPoly,
                NodeIds.RsaSha256ApplicationCertificateType,
                rsaCert));

    assertEndpointsAdvertised(expectations, rsaCert);
  }

  private static EndpointExpectation endpointExpectation(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, CertificateMaterial certificate) {

    return new EndpointExpectation(securityPolicy, certificateTypeId, certificate);
  }

  private static void assertEndpointsAdvertised(
      List<EndpointExpectation> expectations, CertificateMaterial... certificates)
      throws Exception {

    CertificateManager certificateManager =
        manager(
            group(
                NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup,
                certificates));

    List<MessageSecurityMode> modes =
        List.of(MessageSecurityMode.Sign, MessageSecurityMode.SignAndEncrypt);
    Set<EndpointConfig> endpoints = new LinkedHashSet<>();
    for (EndpointExpectation expectation : expectations) {
      for (MessageSecurityMode mode : modes) {
        endpoints.add(
            EndpointConfig.newBuilder()
                .setEndpointCertificateConfig(
                    EndpointCertificateConfig.newBuilder()
                        .setCertificateTypeId(expectation.certificateTypeId())
                        .build())
                .setSecurityPolicy(expectation.securityPolicy())
                .setSecurityMode(mode)
                .build());
      }
    }

    OpcUaServer server = server(endpoints, certificateManager);

    List<EndpointDescription> descriptions =
        server.getApplicationContext().getEndpointDescriptions();

    assertEquals(endpoints.size(), descriptions.size());

    record EndpointKey(String securityPolicyUri, MessageSecurityMode securityMode) {}

    Map<EndpointKey, EndpointDescription> byKey =
        descriptions.stream()
            .collect(
                Collectors.toMap(
                    d -> new EndpointKey(d.getSecurityPolicyUri(), d.getSecurityMode()),
                    Function.identity()));

    for (EndpointExpectation expectation : expectations) {
      for (MessageSecurityMode mode : modes) {
        EndpointDescription description =
            byKey.get(new EndpointKey(expectation.securityPolicy().getUri(), mode));
        assertNotNull(
            description,
            () -> "missing endpoint for " + expectation.securityPolicy() + " / " + mode);
        assertArrayEquals(
            expectation.certificate().certificate().getEncoded(),
            description.getServerCertificate().bytesOrEmpty());
      }
    }
  }

  // Dynamic legacy certificate suppliers are only re-evaluated after the advertised endpoint cache
  // is reset.
  @Test
  public void resetEndpointDescriptionCacheReselectsLegacySupplierCertificate() throws Exception {
    CertificateMaterial first = rsaCertificate("first");
    CertificateMaterial second = rsaCertificate("second");
    CertificateManager certificateManager =
        manager(group(new NodeId(2, "group-a"), first), group(new NodeId(2, "group-b"), second));
    AtomicReference<X509Certificate> certificateRef = new AtomicReference<>(first.certificate());

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(certificateRef::get)
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(endpoint), certificateManager);

    EndpointDescription cachedDescription =
        server.getApplicationContext().getEndpointDescriptions().get(0);
    certificateRef.set(second.certificate());
    EndpointDescription stillCachedDescription =
        server.getApplicationContext().getEndpointDescriptions().get(0);

    assertSame(cachedDescription, stillCachedDescription);
    assertArrayEquals(
        first.certificate().getEncoded(),
        stillCachedDescription.getServerCertificate().bytesOrEmpty());

    server.resetEndpointDescriptionCache();

    EndpointDescription refreshedDescription =
        server.getApplicationContext().getEndpointDescriptions().get(0);

    assertArrayEquals(
        second.certificate().getEncoded(),
        refreshedDescription.getServerCertificate().bytesOrEmpty());
  }

  // A reset that overlaps an in-flight getEndpointDescriptions must still take effect: once
  // resetEndpointDescriptionCache() returns, the next call re-runs endpoint resolution instead
  // of serving descriptions cached by the racing call.
  @Test
  public void resetEndpointDescriptionCacheOverlappingGetStillReselectsCertificate()
      throws Exception {
    CertificateMaterial first = rsaCertificate("first");
    CertificateMaterial second = rsaCertificate("second");
    CertificateManager certificateManager =
        manager(group(new NodeId(2, "group-a"), first), group(new NodeId(2, "group-b"), second));

    AtomicReference<X509Certificate> certificateRef = new AtomicReference<>(first.certificate());
    var gateSupplier = new AtomicBoolean(false);
    var supplierEntered = new CountDownLatch(1);
    var resumeSupplier = new CountDownLatch(1);

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setCertificate(() -> {
              X509Certificate certificate = certificateRef.get();
              if (gateSupplier.get()) {
                supplierEntered.countDown();
                try {
                  resumeSupplier.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new RuntimeException(e);
                }
              }
              return certificate;
            })
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .build();

    OpcUaServer server = server(Set.of(endpoint), certificateManager);

    assertArrayEquals(
        first.certificate().getEncoded(),
        server
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0)
            .getServerCertificate()
            .bytesOrEmpty());

    // Start a resolution that captures the pre-rotation certificate, then pauses mid-flight.
    server.resetEndpointDescriptionCache();
    gateSupplier.set(true);
    Thread reader = new Thread(() -> server.getApplicationContext().getEndpointDescriptions());
    reader.start();
    assertTrue(supplierEntered.await(5, TimeUnit.SECONDS));

    // Rotate the certificate and reset while the stale resolution is still in flight.
    certificateRef.set(second.certificate());
    gateSupplier.set(false);
    Thread resetter = new Thread(server::resetEndpointDescriptionCache);
    resetter.start();

    resumeSupplier.countDown();
    reader.join(5_000);
    resetter.join(5_000);
    assertFalse(reader.isAlive());
    assertFalse(resetter.isAlive());

    assertArrayEquals(
        second.certificate().getEncoded(),
        server
            .getApplicationContext()
            .getEndpointDescriptions()
            .get(0)
            .getServerCertificate()
            .bytesOrEmpty());
  }

  private static RequestHeader requestHeader() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }

  private static OpcUaServer server(
      Set<EndpointConfig> endpoints, CertificateManager certificateManager) {

    OpcUaServerConfig config =
        OpcUaServerConfig.builder()
            .setEndpoints(endpoints)
            .setCertificateManager(certificateManager)
            .setApplicationUri("urn:test:server")
            .setProductUri("urn:test:product")
            .build();

    return new OpcUaServer(config, transportProfile -> null);
  }

  private static CertificateManager manager(TestCertificateGroup... groups) {
    var certificateManager = new DefaultCertificateManager();

    for (TestCertificateGroup group : groups) {
      certificateManager.addCertificateGroup(group.certificateGroupId(), group);
    }

    return certificateManager;
  }

  private static TestCertificateGroup group(NodeId groupId, CertificateMaterial... certificates) {
    return new TestCertificateGroup(groupId, List.of(certificates));
  }

  private static CertificateMaterial rsaCertificate(String commonName) throws Exception {

    return rsaCertificate(NodeIds.RsaSha256ApplicationCertificateType, commonName);
  }

  private static CertificateMaterial rsaCertificate(NodeId certificateTypeId, String commonName)
      throws Exception {

    X509Certificate certificate =
        new SelfSignedCertificateBuilder(rsaKeyPair)
            .setCommonName(commonName)
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:test:" + commonName)
            .build();

    return new CertificateMaterial(
        certificateTypeId, rsaKeyPair, new X509Certificate[] {certificate});
  }

  private static CertificateMaterial nistP256Certificate() {
    return nistP256Cert;
  }

  private static CertificateMaterial eccCertificate(
      NodeId certificateTypeId, KeyPair keyPair, String commonName) throws Exception {

    X509Certificate certificate =
        SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair)
            .setCommonName(commonName)
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:test:" + commonName)
            .build();

    return new CertificateMaterial(certificateTypeId, keyPair, new X509Certificate[] {certificate});
  }

  private record CertificateMaterial(
      NodeId certificateTypeId, KeyPair keyPair, X509Certificate[] certificateChain) {

    X509Certificate certificate() {
      return certificateChain[0];
    }
  }

  private record EndpointExpectation(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, CertificateMaterial certificate) {}

  private record TestCertificateGroup(
      NodeId certificateGroupId, Map<NodeId, CertificateMaterial> certificates)
      implements CertificateGroup {

    private TestCertificateGroup(
        NodeId certificateGroupId, List<CertificateMaterial> certificates) {
      this(certificateGroupId, toCertificateMap(certificates));
    }

    private static Map<NodeId, CertificateMaterial> toCertificateMap(
        List<CertificateMaterial> certificates) {

      Map<NodeId, CertificateMaterial> certificateMap =
          certificates.stream()
              .collect(
                  Collectors.toMap(
                      CertificateMaterial::certificateTypeId,
                      Function.identity(),
                      (left, right) -> right,
                      LinkedHashMap::new));

      return Collections.unmodifiableMap(certificateMap);
    }

    @Override
    public List<NodeId> getSupportedCertificateTypeIds() {
      return List.copyOf(certificates.keySet());
    }

    @Override
    public TrustListManager getTrustListManager() {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean hasCertificate(NodeId certificateTypeId) {
      return certificates.containsKey(certificateTypeId);
    }

    @Override
    public List<Entry> getCertificateEntries() {
      return certificates.values().stream()
          .map(certificate ->
              new CertificateGroup.Entry(
                  certificate.certificateTypeId(), certificate.certificateChain()))
          .toList();
    }

    @Override
    public Optional<KeyPair> getKeyPair(NodeId certificateTypeId) {
      return Optional.ofNullable(certificates.get(certificateTypeId))
          .map(CertificateMaterial::keyPair);
    }

    @Override
    public Optional<X509Certificate[]> getCertificateChain(NodeId certificateTypeId) {
      return Optional.ofNullable(certificates.get(certificateTypeId))
          .map(CertificateMaterial::certificateChain)
          .map(X509Certificate[]::clone);
    }

    @Override
    public void updateCertificate(
        NodeId certificateTypeId, KeyPair keyPair, X509Certificate[] certificateChain) {
      throw new UnsupportedOperationException();
    }

    @Override
    public CertificateQuarantine getCertificateQuarantine() {
      throw new UnsupportedOperationException();
    }

    @Override
    public CertificateValidator getCertificateValidator() {
      return new CertificateValidator.InsecureCertificateValidator();
    }
  }

  @Test
  public void x509TokenPolicyWithExplicitNoneThrows() {
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "certificate", UserTokenType.Certificate, null, null, SecurityPolicy.None.getUri());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            EndpointConfig.newBuilder()
                .setCertificate(mock(X509Certificate.class))
                .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
                .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
                .addTokenPolicy(tokenPolicy)
                .build());
  }

  @Test
  public void x509TokenPolicyInheritingNoneThrows() {
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy("certificate", UserTokenType.Certificate, null, null, null);

    assertThrows(
        IllegalArgumentException.class,
        () -> EndpointConfig.newBuilder().addTokenPolicy(tokenPolicy).build());
  }

  @Test
  public void x509TokenPolicyWithBasic256Sha256IsAccepted() {
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "certificate",
            UserTokenType.Certificate,
            null,
            null,
            SecurityPolicy.Basic256Sha256.getUri());

    assertDoesNotThrow(() -> EndpointConfig.newBuilder().addTokenPolicy(tokenPolicy).build());
  }

  @Test
  public void nonX509TokenPolicyWithNoneIsAccepted() {
    UserTokenPolicy tokenPolicy =
        new UserTokenPolicy(
            "username", UserTokenType.UserName, null, null, SecurityPolicy.None.getUri());

    assertDoesNotThrow(() -> EndpointConfig.newBuilder().addTokenPolicy(tokenPolicy).build());
  }
}
