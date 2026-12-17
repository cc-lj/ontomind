package com.ontomind.tablerelationship.service;

/**
 * 物理名 → 人类可读标签的确定性工具。
 *
 * <p>用于在无 LLM 参与时，给 FK / 推断 FK / 列名匹配关系生成可读的 semanticLabel，
 * 并把多角色外键（billing_address_id / shipping_address_id）在标签上自然区分开。
 */
public final class SemanticNaming {

    private SemanticNaming() {}

    /**
     * "customer_id" / "customerId" / "order_items" → "Customer Id" / "Order Items"。
     * 保留中文字符，连续的非字母数字（含下划线）视作分隔符。
     */
    public static String humanize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String separated = raw.trim()
                // camelCase 边界：customerId → customer Id
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                // 连续大写后接首字母大写的边界：HTTPServer → HTTP Server
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2")
                // 非字母数字（含下划线、点、中划线）统一为空格
                .replaceAll("[^A-Za-z0-9\\u4e00-\\u9fa5]+", " ");
        String[] parts = separated.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) {
                continue;
            }
            sb.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) {
                sb.append(p.substring(1));
            }
            sb.append(' ');
        }
        return sb.toString().trim();
    }

    /** FK / 推断 FK / 列名匹配关系的标签：用源列（即关联键）人类可读名，天然区分多角色。 */
    public static String relationshipLabel(String sourceColumn) {
        String h = humanize(sourceColumn);
        return h.isBlank() ? sourceColumn : h;
    }

    /** 桥接表合成的多对多关系标签：两个实体的人类可读名。 */
    public static String bridgeLabel(String leftTable, String rightTable) {
        return humanize(leftTable) + " · " + humanize(rightTable);
    }
}
