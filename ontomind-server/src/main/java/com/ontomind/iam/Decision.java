package com.ontomind.iam;

import java.util.Set;

/**
 * PDP 决策结果。
 * <ul>
 *   <li>deniedPredicates / deniedClasses：DENY 数据策略的拒绝名单（隐藏这些属性 / 这些类的实例数据）。</li>
 *   <li>allowedPredicates / allowedClasses：ALLOW 数据策略的允许名单（仅这些属性 / 这些类的实例数据可见）。</li>
 * </ul>
 * 空集 = 无对应限制。
 */
public record Decision(boolean allow, String denyReason,
                       Set<String> deniedPredicates, Set<String> deniedClasses,
                       Set<String> allowedPredicates, Set<String> allowedClasses) {

    public static Decision allowDecision() {
        return new Decision(true, null, Set.of(), Set.of(), Set.of(), Set.of());
    }

    public static Decision allowDecision(Set<String> deniedPredicates, Set<String> deniedClasses,
                                         Set<String> allowedPredicates, Set<String> allowedClasses) {
        return new Decision(true, null,
                deniedPredicates == null ? Set.of() : deniedPredicates,
                deniedClasses == null ? Set.of() : deniedClasses,
                allowedPredicates == null ? Set.of() : allowedPredicates,
                allowedClasses == null ? Set.of() : allowedClasses);
    }

    public static Decision deny(String reason) {
        return new Decision(false, reason, Set.of(), Set.of(), Set.of(), Set.of());
    }
}
