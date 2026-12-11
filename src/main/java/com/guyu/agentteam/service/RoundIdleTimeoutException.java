package com.guyu.agentteam.service;

/** 回合流内空闲超时：事件间隔（且无工具在跑）超过「回合限制」的空闲上限，看门狗按超时收尾 */
public class RoundIdleTimeoutException extends RuntimeException {
    public RoundIdleTimeoutException(String message) {
        super(message);
    }
}
