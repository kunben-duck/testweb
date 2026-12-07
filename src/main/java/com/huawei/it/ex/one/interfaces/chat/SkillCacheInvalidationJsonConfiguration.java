/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import com.huawei.it.ex.one.interfaces.chat.dto.InvalidateSkillCacheRequest;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.Jackson2JsonDecoder;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.util.MimeType;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Map;

/** Require a complete JSON document before acknowledging an invalidation batch. */
@Configuration(proxyBeanMethods = false)
public class SkillCacheInvalidationJsonConfiguration {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Mvc implements WebMvcConfigurer {
        @Override
        public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
            for (var converter : converters) {
                if (converter instanceof MappingJackson2HttpMessageConverter json) {
                    json.registerObjectMappersForType(InvalidateSkillCacheRequest.class, mappings ->
                            register(mappings, json.getSupportedMediaTypes(), json.getObjectMapper()));
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    static class Reactive implements WebFluxConfigurer {
        @Override
        public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
            configurer.defaultCodecs().configureDefaultCodec(codec -> {
                if (codec instanceof Jackson2JsonDecoder json) {
                    json.registerObjectMappersForType(InvalidateSkillCacheRequest.class, mappings ->
                            register(mappings, json.getDecodableMimeTypes(), json.getObjectMapper()));
                }
            });
        }
    }

    private static <T extends MimeType> void register(Map<T, ObjectMapper> mappings, List<T> types, ObjectMapper base) {
        if (mappings.isEmpty()) {
            ObjectMapper strict = base.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            types.forEach(type -> mappings.put(type, strict));
        }
    }
}
