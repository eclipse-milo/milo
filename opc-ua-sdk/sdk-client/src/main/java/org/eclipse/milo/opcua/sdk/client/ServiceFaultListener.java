/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;

public interface ServiceFaultListener {

  /**
   * A {@link ServiceFault} has occurred.
   *
   * @param serviceFault the {@link ServiceFault}.
   */
  void onServiceFault(ServiceFault serviceFault);

  /**
   * A {@link ServiceFault} has occurred in response to {@code request}.
   *
   * <p>{@link OpcUaClient} calls this method. Override it to see which request failed, for example
   * to tell which Session the request's authentication token named. The default implementation
   * calls {@link #onServiceFault(ServiceFault)}.
   *
   * @param request the request the {@link ServiceFault} answered.
   * @param serviceFault the {@link ServiceFault}.
   */
  default void onServiceFault(UaRequestMessageType request, ServiceFault serviceFault) {
    onServiceFault(serviceFault);
  }
}
