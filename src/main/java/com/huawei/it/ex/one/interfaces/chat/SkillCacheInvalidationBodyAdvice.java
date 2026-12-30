/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import com.huawei.it.ex.one.interfaces.chat.dto.InvalidateSkillCacheRequest;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJacksonInputMessage;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Type;

/** Bound internal JSON bodies before MVC materializes either the byte array or the list of skills. */
@ControllerAdvice(assignableTypes = {DomainAgentSkillCacheController.class, ProactiveRunController.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SkillCacheInvalidationBodyAdvice extends RequestBodyAdviceAdapter {
    private static final int MAX_BODY_BYTES = 256 * 1024;

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converter) {
        return targetType == InvalidateSkillCacheRequest.class
                || (targetType == byte[].class && parameter.getContainingClass() == ProactiveRunController.class);
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        checkSize(input.getHeaders().getContentLength());
        // Content-Length may be absent or understated. Never read the unbounded stream into a JSON object.
        byte[] bytes = input.getBody().readNBytes(MAX_BODY_BYTES + 1);
        checkSize(bytes.length);
        return new MappingJacksonInputMessage(new ByteArrayInputStream(bytes), input.getHeaders());
    }

    private static void checkSize(long size) {
        if (size > MAX_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Request body exceeds 256 KiB");
        }
    }
}
