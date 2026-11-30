/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding;

import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultEncodingManager implements EncodingManager {

  private final Map<QualifiedName, DataTypeEncoding> encodings = new ConcurrentHashMap<>();

  @Override
  public void registerEncoding(DataTypeEncoding encoding) {
    encodings.put(encoding.getEncodingName(), encoding);
  }

  @Override
  public boolean hasEncoding(QualifiedName encodingName) {
    return encodings.containsKey(encodingName);
  }

  @Override
  public @Nullable DataTypeEncoding getEncoding(QualifiedName encodingName) {
    return encodings.get(encodingName);
  }

  @Override
  public @Nullable DataTypeEncoding removeEncoding(QualifiedName encodingName) {
    return encodings.remove(encodingName);
  }

  public static DefaultEncodingManager createAndInitialize() {
    DefaultEncodingManager encodingManager = new DefaultEncodingManager();
    encodingManager.registerEncoding(OpcUaDefaultBinaryEncoding.getInstance());

    if (OptionalEncodings.XML != null) {
      encodingManager.registerEncoding(OptionalEncodings.XML);
    }
    if (OptionalEncodings.JSON != null) {
      encodingManager.registerEncoding(OptionalEncodings.JSON);
    }

    return encodingManager;
  }

  private static final class OptionalEncodings {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultEncodingManager.class);

    private static final @Nullable DataTypeEncoding XML =
        load("XML", "org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaDefaultXmlEncoding");
    private static final @Nullable DataTypeEncoding JSON =
        load("JSON", "org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaDefaultJsonEncoding");

    private static @Nullable DataTypeEncoding load(String format, String className) {
      try {
        Class<?> clazz = DefaultEncodingManager.class.getClassLoader().loadClass(className);
        var encoding = (DataTypeEncoding) clazz.getMethod("getInstance").invoke(null);
        LOGGER.debug("Default {} encoding found", format);
        return encoding;
      } catch (ClassNotFoundException
          | NoSuchMethodException
          | IllegalAccessException
          | InvocationTargetException e) {
        LOGGER.debug("Default {} encoding not found", format);
        return null;
      }
    }
  }
}
