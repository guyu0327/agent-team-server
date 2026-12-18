package com.guyu.agentteam.dto;

import java.util.List;

/** 拉取到的供应商模型 ID 列表（已按字母序排序，供用户挑选加入） */
public record ModelListResult(List<String> models) {
}
