package com.ontomind.iam;

import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.stereotype.Component;

/**
 * ABAC 条件求值（SpEL，§6.3）。条件表达式通过 {@code #attributes['key']} 访问主体属性。
 * <p>条件为空 → 通过；求值失败 → fail-closed（false）。</p>
 */
@Component
public class ConditionEvaluator {

    private final SpelExpressionParser parser = new SpelExpressionParser();

    public boolean evaluate(String condition, Subject subject) {
        if (condition == null || condition.isBlank()) {
            return true;
        }
        try {
            StandardEvaluationContext ctx = new StandardEvaluationContext();
            ctx.setVariable("attributes", subject.attributes());
            Expression expr = parser.parseExpression(condition);
            return Boolean.TRUE.equals(expr.getValue(ctx, Boolean.class));
        } catch (Exception e) {
            return false; // 求值失败 fail-closed
        }
    }
}
