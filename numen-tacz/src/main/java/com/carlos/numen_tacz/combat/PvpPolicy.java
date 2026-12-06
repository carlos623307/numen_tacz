package com.carlos.numen_tacz.combat;

import java.util.Locale;
import java.util.Optional;

/**
 * PVP 本能策略（2026-11-14 第九次交接拍板）。
 *
 * <ul>
 *   <li>{@link #OFF}：PVP 本能完全关闭，只打原版敌对生物；模型仍可用显式任务打玩家；</li>
 *   <li>{@link #RETALIATE}：只还手——玩家打过她、或正在和她交战，才会被重新锁定；</li>
 *   <li>{@link #ALWAYS}：附近玩家都算候选（测试/服务器混战用，默认不开）；</li>
 *   <li>{@link #ANYTHING}：ALWAYS + 同伴互打（Q1，仍需过 {@code CompanionTargets}）。</li>
 * </ul>
 *
 * <p>不管哪种策略，都要过 numen 的 {@code Permission.judge}；主人只是“允许被打时还手”，
 * 不是无视权限。主人想让住手：让模型调 {@code tacz.gun.auto_engage(false)}，
 * 或用 {@code /taczt pvp off}。
 */
public enum PvpPolicy {
    OFF("off"),
    RETALIATE("retaliate"),
    ALWAYS("always"),
    /**
     * 无差别索敌（2026-11-29 Q1）：等于 {@link #ALWAYS} + <b>同伴也打</b>（48 格内）。
     *
     * <p>{@code /taczt pvp anything} 落这个档；实际能不能打仍由
     * {@code CompanionTargets} 的同意/击杀抑制/熔断判定。主人默认仍受保护
     * （{@code pvp_ffa_owner=false}）。
     */
    ANYTHING("anything");

    private final String id;

    PvpPolicy(String id) {
        this.id = id;
    }

    public String id() {
        return this.id;
    }

    /** 是否「附近所有合法玩家都算候选」（always / anything）。 */
    public boolean huntsAll() {
        return this == ALWAYS || this == ANYTHING;
    }

    public static Optional<PvpPolicy> parse(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String normalized = text.trim().toLowerCase(Locale.ROOT);
        for (PvpPolicy policy : values()) {
            if (policy.id.equals(normalized)) {
                return Optional.of(policy);
            }
        }
        return Optional.empty();
    }
}
