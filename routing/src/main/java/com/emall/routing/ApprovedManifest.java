package com.emall.routing;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class ApprovedManifest {
    private ApprovedManifest() {
    }

    static <T> T read(Path file, String approvedSha256, int maximumBytes, ObjectMapper json, Class<T> type)
            throws IOException {
        if (approvedSha256 == null || !approvedSha256.matches("[a-fA-F0-9]{64}")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "an independently approved SHA-256 is required");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(maximumBytes + 1);
        }
        if (bytes.length > maximumBytes) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "manifest exceeds its size limit");
        }
        try {
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!actual.equalsIgnoreCase(approvedSha256)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "manifest does not match the approved digest");
            }
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
        // Approval covers the supplied identifiers, not truncated or string-coerced
        // substitutes.
        ObjectMapper strict = json.copy();
        strict.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
        return strict.readerFor(type)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(bytes);
    }
}
