package com.guyu.agentteam.dto;

/**
 * 网络代理配置：mode 三选一（direct 直接连接 / system 跟随系统 / manual 手动配置）；
 * address 仅 manual 模式有效。PUT 两字段都传；GET 回当前生效值。
 */
public record OutboundProxyDto(String mode, String address) {
}
