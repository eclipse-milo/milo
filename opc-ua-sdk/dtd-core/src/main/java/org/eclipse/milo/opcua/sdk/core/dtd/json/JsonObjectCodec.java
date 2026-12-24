/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core.dtd.json;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.eclipse.milo.opcua.sdk.core.dtd.AbstractBsdCodec;
import org.eclipse.milo.opcua.sdk.core.dtd.BsdStructWrapper;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.jspecify.annotations.Nullable;
import org.opcfoundation.opcua.binaryschema.StructuredType;

public class JsonObjectCodec extends AbstractBsdCodec<JsonObject, JsonElement> {

  private final Gson gson;

  public JsonObjectCodec(
      String namespaceUri, NodeId dataTypeId, NodeId encodingId, StructuredType structuredType) {

    super(namespaceUri, dataTypeId, encodingId, structuredType);

    gson = new GsonBuilder().setPrettyPrinting().create();
  }

  @Override
  protected JsonObject createStructure(String name, LinkedHashMap<String, JsonElement> members) {
    JsonObject object = new JsonObject();

    members.forEach(object::add);

    return object;
  }

  @Override
  protected JsonElement opcUaToMemberTypeScalar(String name, Object value, String typeName) {
    if (value == null) {
      return JsonNull.INSTANCE;
    } else if (value instanceof Number number) {
      if (value instanceof UByte ub) {
        return new JsonPrimitive(ub.shortValue());
      } else if (value instanceof UShort us) {
        return new JsonPrimitive(us.intValue());
      } else if (value instanceof UInteger ui) {
        return new JsonPrimitive(ui.longValue());
      } else if (value instanceof ULong ul) {
        return new JsonPrimitive(ul.toBigInteger());
      } else {
        return new JsonPrimitive(number);
      }
    } else if (value instanceof Boolean b) {
      return new JsonPrimitive(b);
    } else if (value instanceof String s) {
      return new JsonPrimitive(s);
    } else if (value instanceof Character c) {
      return new JsonPrimitive(c);
    } else if (value instanceof JsonElement jsonElement) {
      return jsonElement;
    } else if (value instanceof DateTime dateTime) {
      return new JsonPrimitive(dateTime.getUtcTime());
    } else if (value instanceof UUID) {
      return new JsonPrimitive(value.toString());
    } else if (value instanceof LocalizedText) {
      return gson.toJsonTree(value);
    } else if (value instanceof QualifiedName) {
      return gson.toJsonTree(value);
    } else if (value instanceof ByteString byteString) {
      byte[] bs = byteString.bytesOrEmpty();
      JsonArray array = new JsonArray();
      for (Byte b : bs) {
        array.add(new JsonPrimitive(b));
      }
      return array;
    } else if (value instanceof XmlElement xmlElement) {
      String fragment = xmlElement.fragment();
      return fragment != null ? new JsonPrimitive(fragment) : JsonNull.INSTANCE;
    } else if (value instanceof NodeId id) {
      String nodeId = id.toParseableString();
      return new JsonPrimitive(nodeId);
    } else if (value instanceof ExpandedNodeId eni) {
      String xNodeId = eni.toParseableString();
      return new JsonPrimitive(xNodeId);
    } else if (value instanceof StatusCode statusCode) {
      long code = statusCode.value();
      return new JsonPrimitive(code);
    } else if (value instanceof BsdStructWrapper<?> wrapper
        && wrapper.object() instanceof JsonElement element) {
      // Nested struct fields decoded by another JsonObjectCodec come back
      // wrapped in BsdStructWrapper (AbstractBsdCodec.decodeBinary always wraps
      // so the result satisfies the UaStructuredType return contract). Unwrap
      // the JsonObject so it can sit directly inside the parent JsonObject.
      return element;
    } else {
      throw new RuntimeException("could not create JsonElement for value: " + value);
    }
  }

  @Override
  protected JsonElement opcUaToMemberTypeArray(String name, Object values, String typeName) {
    if (values == null) {
      return JsonNull.INSTANCE;
    } else {
      JsonArray array = new JsonArray();

      if (values instanceof Object[] objects) {
        for (Object value : objects) {
          array.add(opcUaToMemberTypeScalar(name, value, typeName));
        }
      } else if (values instanceof Number number) {
        // This is a bit array...
        return new JsonPrimitive(number);
      }

      return array;
    }
  }

  @Override
  protected Object memberTypeToOpcUaScalar(JsonElement member, String typeName) {
    if (member == null || member.isJsonNull()) {
      return null;
    } else if (member.isJsonArray()) {
      JsonArray array = member.getAsJsonArray();

      switch (typeName) {
        case "ByteString":
          {
            byte[] bs = new byte[array.size()];

            for (int i = 0; i < array.size(); i++) {
              bs[i] = array.get(i).getAsByte();
            }

            return ByteString.of(bs);
          }

        default:
          return array;
      }
    } else if (member.isJsonObject()) {
      JsonObject jsonObject = member.getAsJsonObject();

      return switch (typeName) {
        case "QualifiedName" ->
            new QualifiedName(
                jsonObject.get("namespaceIndex").getAsInt(), jsonObject.get("name").getAsString());
        case "LocalizedText" ->
            new LocalizedText(
                jsonObject.get("locale").getAsString(), jsonObject.get("text").getAsString());
        default -> jsonObject;
      };
    } else if (member.isJsonPrimitive()) {
      JsonPrimitive primitive = member.getAsJsonPrimitive();

      if (primitive.isBoolean()) {
        return primitive.getAsBoolean();
      } else if (primitive.isString()) {
        return switch (typeName) {
          case "Guid" -> UUID.fromString(primitive.getAsString());
          case "NodeId" -> NodeId.parseSafe(primitive.getAsString()).orElse(NodeId.NULL_VALUE);
          case "ExpandedNodeId" -> ExpandedNodeId.parse(primitive.getAsString());
          case "XmlElement" -> new XmlElement(primitive.getAsString());
          default -> primitive.getAsString();
        };
      } else if (primitive.isNumber()) {
        return switch (typeName) {
          case "Bit" -> primitive.getAsInt();
          case "SByte" -> primitive.getAsByte();
          case "Int16" -> primitive.getAsShort();
          case "Int32" -> primitive.getAsInt();
          case "Int64" -> primitive.getAsLong();
          case "Byte" -> ubyte(primitive.getAsShort());
          case "UInt16" -> ushort(primitive.getAsInt());
          case "UInt32" -> uint(primitive.getAsLong());
          case "UInt64" -> ulong(primitive.getAsBigInteger());
          case "Float" -> primitive.getAsFloat();
          case "Double" -> primitive.getAsDouble();
          case "DateTime" -> new DateTime(primitive.getAsLong());
          case "StatusCode" -> new StatusCode(primitive.getAsLong());
          default -> primitive.getAsNumber();
        };
      }
    }

    return null;
  }

  @Override
  protected @Nullable Object memberTypeToOpcUaArray(JsonElement member, String typeName) {
    if ("Bit".equals(typeName)) {
      return member.getAsJsonPrimitive().getAsInt();
    } else if (member.isJsonNull()) {
      return null;
    } else {
      JsonArray array = member.getAsJsonArray();

      Object[] values = new Object[array.size()];

      for (int i = 0; i < array.size(); i++) {
        JsonElement element = array.get(i);
        values[i] = memberTypeToOpcUaScalar(element, typeName);
      }

      return values;
    }
  }

  @Override
  protected Map<String, JsonElement> getMembers(JsonObject value) {
    LinkedHashMap<String, JsonElement> members = new LinkedHashMap<>();

    value.entrySet().forEach(e -> members.put(e.getKey(), e.getValue()));

    return members;
  }
}
