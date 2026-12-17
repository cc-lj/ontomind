package com.ontomind.instantiation.util;

import java.util.regex.Pattern;

/**
 * 实例命名图 URI 的「换图不删图」版本后缀工具。
 *
 * <p>覆盖/清空数据时会把 graph_uri 换成 {@code base__v<时间戳>}，让旧图变孤儿、装载期间读者照常读旧数据。
 * 旧实现直接在「当前 graph_uri」上再追加后缀，导致每次覆盖都叠一层（{@code __v1__v2__v3…}），
 * 最终超过 tm_instantiation_task.jena_model_name 的列宽导致加载成功后保存任务失败。
 * 这里统一「先剥掉已有后缀、再追加一层」，保证 URI 长度恒定。</p>
 */
public final class GraphUriUtil {

    /** 与前端 {@code displayGraphUri} 同口径：剥掉结尾一层或多层 __v<时间戳>。 */
    private static final Pattern VERSION_SUFFIX = Pattern.compile("(__v\\d+)+$");

    private GraphUriUtil() {
    }

    /** 去掉命名图 URI 结尾的 __v<时间戳> 版本指纹；null/空原样返回。 */
    public static String stripVersionSuffix(String graphUri) {
        if (graphUri == null || graphUri.isEmpty()) {
            return graphUri;
        }
        return VERSION_SUFFIX.matcher(graphUri).replaceFirst("");
    }

    /** 生成下一版命名图 URI：base + 单层 __v<时间戳>（不会累积历史后缀）；null 原样返回。 */
    public static String nextVersionedUri(String graphUri, long timestamp) {
        if (graphUri == null) {
            return null;
        }
        return stripVersionSuffix(graphUri) + "__v" + timestamp;
    }
}
