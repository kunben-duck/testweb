/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.service.hook.DefaultChatFlowHookPublisher;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatFlowHookConfiguration.Settings.class)
public class ChatFlowHookConfiguration {
    @ConfigurationProperties("financeex.chat-flow-hook")
    public record Settings(boolean enabled, @DefaultValue("256") int queueCapacity,
                           @DefaultValue("5s") Duration queueWaitTimeout) { }

    @Bean
    @Lazy(false)
    ChatFlowHookPublisher chatFlowHookPublisher(Settings settings, ObjectProvider<ChatFlowHook> hooks,
                                                ConfigurableListableBeanFactory factory) {
        if (!settings.enabled()) {
            return ChatFlowHookPublisher.NOOP;
        }
        // FactoryBean 此时可能尚未暴露实际类型；单例初始化完成后再统一发现并判断是否为空。
        return new DefaultChatFlowHookPublisher(() -> hooks.orderedStream().toList(),
                settings.queueCapacity(), settings.queueWaitTimeout(), factory.getBeanClassLoader());
    }
}
