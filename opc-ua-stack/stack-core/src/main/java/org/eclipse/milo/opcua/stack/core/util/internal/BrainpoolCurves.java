/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.internal;

import java.math.BigInteger;
import java.security.Key;
import java.security.interfaces.ECKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** The Brainpool domain parameters (RFC 5639) that OPC UA policies use. */
@NullMarked
public final class BrainpoolCurves {

  public static final ECParameterSpec P256R1 =
      curve(
          "A9FB57DBA1EEA9BC3E660A909D838D726E3BF623D52620282013481D1F6E5377",
          "7D5A0975FC2C3057EEF67530417AFFE7FB8055C126DC5C6CE94A4B44F330B5D9",
          "26DC5C6CE94A4B44F330B5D9BBD77CBF958416295CF7E1CE6BCCDC18FF8C07B6",
          "8BD2AEB9CB7E57CB2C4B482FFC81B7AFB9DE27E1E3BD23C23A4453BD9ACE3262",
          "547EF835C3DAC4FD97F8461A14611DC9C27745132DED8E545C1D54C72F046997",
          "A9FB57DBA1EEA9BC3E660A909D838D718C397AA3B561A6F7901E0E82974856A7");

  public static final ECParameterSpec P384R1 =
      curve(
          "8CB91E82A3386D280F5D6F7E50E641DF152F7109ED5456B412B1DA197FB71123"
              + "ACD3A729901D1A71874700133107EC53",
          "7BC382C63D8C150C3C72080ACE05AFA0C2BEA28E4FB22787139165EFBA91F90F"
              + "8AA5814A503AD4EB04A8C7DD22CE2826",
          "04A8C7DD22CE28268B39B55416F0447C2FB77DE107DCD2A62E880EA53EEB62D5"
              + "7CB4390295DBC9943AB78696FA504C11",
          "1D1C64F068CF45FFA2A63A81B7C13F6B8847A3E77EF14FE3DB7FCAFE0CBD10E8"
              + "E826E03436D646AAEF87B2E247D4AF1E",
          "8ABE1D7520F9C2A45CB1EB8E95CFD55262B70B29FEEC5864E19C054FF9912928"
              + "0E4646217791811142820341263C5315",
          "8CB91E82A3386D280F5D6F7E50E641DF152F7109ED5456B31F166E6CAC0425A7"
              + "CF3AB6AF6B7FC3103B883202E9046565");

  private BrainpoolCurves() {}

  /** Returns whether {@code key} is on one of these curves, whichever provider made it. */
  public static boolean contains(Key key) {
    if (key instanceof ECKey ecKey) {
      ECParameterSpec params = ecKey.getParams();

      return isSame(P256R1, params) || isSame(P384R1, params);
    }

    return false;
  }

  private static boolean isSame(ECParameterSpec expected, @Nullable ECParameterSpec actual) {
    return actual != null
        && expected.getCurve().equals(actual.getCurve())
        && expected.getGenerator().equals(actual.getGenerator())
        && expected.getOrder().equals(actual.getOrder())
        && expected.getCofactor() == actual.getCofactor();
  }

  private static ECParameterSpec curve(
      String p, String a, String b, String x, String y, String order) {

    return new ECParameterSpec(
        new EllipticCurve(new ECFieldFp(hex(p)), hex(a), hex(b)),
        new ECPoint(hex(x), hex(y)),
        hex(order),
        1);
  }

  private static BigInteger hex(String value) {
    return new BigInteger(value, 16);
  }
}
