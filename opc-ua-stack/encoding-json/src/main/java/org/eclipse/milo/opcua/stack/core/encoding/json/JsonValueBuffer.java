/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.json;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;
import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;

/** Buffers JSON without discarding duplicate names or rounding numeric tokens. */
final class JsonValueBuffer {
  private JsonValueBuffer() {}

  /** The deepest a buffered JSON value may nest objects and arrays: 4 per MaxRecursionDepth. */
  static int maxContainerDepth(EncodingLimits limits) {
    // The decoders count nesting levels, one per structure, Variant, and DiagnosticInfo, against
    // MaxRecursionDepth, as OpcUaBinaryDecoder does. A value is buffered before its levels are
    // counted, so this bound only guards the buffering, which recurses once per container here and
    // again in Gson when the tree is written back out. It must not refuse what the counts allow. A
    // Variant level takes two containers, its object and its Value array, and a structure level at
    // most two, its object and an array holding it. Four per level leaves room for that, and still
    // stops JSON that nests containers with no OPC UA structure (thousands of "[") long before the
    // stack runs out. The bodies of ExtensionObjects in Variants are buffered with the value but
    // counted only when decoded, so very deep nesting through them can reach this bound first.
    long maxDepth = 4L * Math.max(0, limits.getMaxRecursionDepth());

    return (int) Math.min(Integer.MAX_VALUE, maxDepth);
  }

  static JsonReader newReader(Reader input, EncodingLimits limits) {
    // Reader input has no byte count. Bound UTF-16 code units, including whitespace and names,
    // before Gson allocates strings. Retain a finite buffer budget for unlimited message sizes.
    int maxCharacters = limits.getMaxMessageSize();
    if (maxCharacters <= 0) maxCharacters = EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE;
    final int limit = maxCharacters;
    var reader =
        new JsonReader(
            new FilterReader(input) {
              private long remaining = limit;

              @Override
              public int read(char[] buffer, int offset, int length) throws IOException {
                int count = super.read(buffer, offset, (int) Math.min(length, remaining + 1));
                if (count > 0) {
                  remaining -= count;
                  if (remaining < 0) {
                    throw new UaSerializationException(
                        StatusCodes.Bad_EncodingLimitsExceeded,
                        "JSON input exceeds character limit: " + limit);
                  }
                }
                return count;
              }
            });
    limitNesting(reader, limits);
    return reader;
  }

  /** A reader over a value that was already buffered, and so already checked against limits. */
  static JsonReader newReader(JsonElement buffered, EncodingLimits limits) {
    var reader = new JsonReader(new StringReader(buffered.toString()));
    limitNesting(reader, limits);
    return reader;
  }

  // Gson's own nesting limit, 255 containers by default, would refuse values the decoders must
  // read. Raise it to the same bound; it remains a guard for reads that don't buffer, such as
  // JsonReader.skipValue().
  private static void limitNesting(JsonReader reader, EncodingLimits limits) {
    reader.setNestingLimit(maxContainerDepth(limits));
  }

  static JsonElement read(JsonReader reader, EncodingLimits limits) throws IOException {
    return read(reader, 0, maxContainerDepth(limits));
  }

  private static JsonElement read(JsonReader reader, int depth, int maxDepth) throws IOException {
    JsonToken token = reader.peek();
    if (token == JsonToken.BEGIN_OBJECT || token == JsonToken.BEGIN_ARRAY) {
      if (depth >= maxDepth) {
        throw nestingExceeded(maxDepth);
      }
      try {
        if (token == JsonToken.BEGIN_OBJECT) {
          reader.beginObject();
        } else {
          reader.beginArray();
        }
      } catch (MalformedJsonException e) {
        // Gson counts nesting from the start of the document, not of this value, so it can refuse
        // first. Once a container token is peeked, its nesting limit is the only reason it can.
        throw nestingExceeded(reader.getNestingLimit());
      }
    }
    return switch (token) {
      case BEGIN_OBJECT -> {
        var object = new JsonObject();
        while (reader.hasNext()) {
          String name = reader.nextName();
          if (object.has(name)) {
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError, "Duplicate JSON field: " + name);
          }
          object.add(name, read(reader, depth + 1, maxDepth));
        }
        reader.endObject();
        yield object;
      }
      case BEGIN_ARRAY -> {
        var array = new JsonArray();
        while (reader.hasNext()) array.add(read(reader, depth + 1, maxDepth));
        reader.endArray();
        yield array;
      }
      // Parsing only the number token retains its lexeme (including -0 and large integers).
      case NUMBER -> JsonParser.parseString(reader.nextString());
      case STRING -> new JsonPrimitive(reader.nextString());
      case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
      case NULL -> {
        reader.nextNull();
        yield JsonNull.INSTANCE;
      }
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "Expected JSON value, got: " + token);
    };
  }

  private static UaSerializationException nestingExceeded(int maxDepth) {
    return new UaSerializationException(
        StatusCodes.Bad_EncodingLimitsExceeded, "JSON nesting exceeds limit: " + maxDepth);
  }
}
