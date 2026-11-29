package com.rtb.m2;

/**
 * ad_target 的一行定向条件（M2 内存倒排索引用）。
 *
 * @param adId     广告 ID
 * @param dimType  维度：1 地域 / 2 年龄段 / 3 性别 / 4 兴趣 / 5 系统 / 6 设备
 * @param dimValue 定向值，如 110000 / 25-30 / male
 */
public record TargetRow(long adId, int dimType, String dimValue) {
}
