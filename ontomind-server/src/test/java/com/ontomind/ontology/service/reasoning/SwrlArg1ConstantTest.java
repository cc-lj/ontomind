package com.ontomind.ontology.service.reasoning;

import com.ontomind.oxirs.RuleProfile;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFList;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归测试：SWRL 原子第 1 位（subject / argument1）写常量个体时，
 * 物化转换必须输出 <IRI> 而不是误当成变量 ?名。
 *
 * <p>根因见 issue #18：{@link ReasoningService#convertAtomToJenaClause} 对 argument1
 * 曾走 getSwrlArgVarName（兜底一律当变量），现已统一走 getSwrlArgAsValue。
 *
 * <p>测试通过反射直接调用 OxiRS 路径的 {@code buildJenaRuleFromProfile}，
 * 该路径与 Jena GenericRuleReasoner 路径共用同一处 convertAtomToJenaClause，
 * 无需 Spring/TDB2 环境即可覆盖三处受影响原子（类/对象属性/数据属性）。
 */
class SwrlArg1ConstantTest {

    private static final String SWRL_NS = "http://www.w3.org/2003/11/swrl#";
    private static final String ONTO_NS = "http://ontomind.org/ontology#";
    private static final String VAR_NS = "http://www.example.org/variable#";
    private static final String RULE_IRI = ONTO_NS + "Rule_Arg1Constant";

    @Test
    void argument1ConstantMaterializesAsIriNotVariable() throws Exception {
        Model model = ModelFactory.createDefaultModel();
        addSwrlImpWithConstantInArgument1(model);

        RuleProfile profile = new RuleProfile(RULE_IRI, "TestRule",
                "observedIn(:Anom_Vib, ?t)", RuleProfile.RuleType.CONDITIONAL_DERIVATION);

        Method m = ReasoningService.class.getDeclaredMethod(
                "buildJenaRuleFromProfile", RuleProfile.class, Model.class);
        m.setAccessible(true);
        String result = (String) m.invoke(new ReasoningService(), profile, model);

        // 1) 第 1 位常量个体 → 必须是 <IRI>，而非 ?Anom_Vib（本次修复的核心断言）
        assertTrue(result.contains(
                        "<" + ONTO_NS + "Anom_Vib> <" + ONTO_NS + "observedIn> ?t"),
                "argument1 常量个体应输出 <IRI>：\n" + result);
        assertFalse(result.contains("?Anom_Vib"),
                "argument1 常量个体被误当成变量 ?Anom_Vib：\n" + result);

        // 2) 第 2 位常量个体（对照组，原本就正常）→ 仍输出 <IRI>
        assertTrue(result.contains(
                        "?a <" + ONTO_NS + "observedIn> <" + ONTO_NS + "Run_TC107>"),
                "argument2 常量个体应输出 <IRI>：\n" + result);

        // 3) 数据属性原子第 1 位常量个体 → 同样输出 <IRI>
        assertTrue(result.contains(
                        "<" + ONTO_NS + "Anom_Vib> <" + ONTO_NS + "hasLevel> \"high\""),
                "数据属性 argument1 常量个体应输出 <IRI>：\n" + result);

        // 4) 类原子第 1 位仍是变量 → 回归不受影响
        assertTrue(result.contains("?x rdf:type <" + ONTO_NS + "Anomaly>"),
                "类原子变量 argument1 应保持 ?x：\n" + result);
    }

    /**
     * 构造一条 swrl:Imp，body 含三类原子（第 1 位常量 / 第 2 位常量 / 数据属性第 1 位常量），
     * head 含一个类原子（变量第 1 位），覆盖 convertAtomToJenaClause 的全部分支。
     */
    private void addSwrlImpWithConstantInArgument1(Model model) {
        Property type = RDF.type;
        Property swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
        Property swrlHead = ResourceFactory.createProperty(SWRL_NS + "head");
        Property propertyPred = ResourceFactory.createProperty(SWRL_NS + "propertyPredicate");
        Property classPred = ResourceFactory.createProperty(SWRL_NS + "classPredicate");
        Property arg1 = ResourceFactory.createProperty(SWRL_NS + "argument1");
        Property arg2 = ResourceFactory.createProperty(SWRL_NS + "argument2");

        Resource varType = ResourceFactory.createResource(SWRL_NS + "Variable");
        Resource classAtomType = ResourceFactory.createResource(SWRL_NS + "ClassAtom");
        Resource indPropAtomType = ResourceFactory.createResource(SWRL_NS + "IndividualPropertyAtom");
        Resource dataPropAtomType = ResourceFactory.createResource(SWRL_NS + "DatavaluedPropertyAtom");

        Resource anomVib = model.createResource(ONTO_NS + "Anom_Vib");   // 常量个体
        Resource runTc107 = model.createResource(ONTO_NS + "Run_TC107"); // 常量个体
        Resource observedIn = model.createResource(ONTO_NS + "observedIn");
        Resource hasLevel = model.createResource(ONTO_NS + "hasLevel");
        Resource anomaly = model.createResource(ONTO_NS + "Anomaly");

        // 变量（带 /variable# URI + 显式 rdf:type swrl:Variable，兼容两种识别路径）
        Resource varT = model.createResource(VAR_NS + "t");
        Resource varA = model.createResource(VAR_NS + "a");
        Resource varX = model.createResource(VAR_NS + "x");
        for (Resource v : new Resource[]{varT, varA, varX}) {
            v.addProperty(type, varType);
        }

        // body 原子1：对象属性，argument1 常量个体（bug 触发点）
        Resource atom1 = model.createResource();
        atom1.addProperty(type, indPropAtomType);
        atom1.addProperty(propertyPred, observedIn);
        atom1.addProperty(arg1, anomVib);
        atom1.addProperty(arg2, varT);

        // body 原子2：对象属性，argument2 常量个体（对照组）
        Resource atom2 = model.createResource();
        atom2.addProperty(type, indPropAtomType);
        atom2.addProperty(propertyPred, observedIn);
        atom2.addProperty(arg1, varA);
        atom2.addProperty(arg2, runTc107);

        // body 原子3：数据属性，argument1 常量个体
        Resource atom3 = model.createResource();
        atom3.addProperty(type, dataPropAtomType);
        atom3.addProperty(propertyPred, hasLevel);
        atom3.addProperty(arg1, anomVib);
        atom3.addProperty(arg2, model.createLiteral("high"));

        // head 原子：类原子，argument1 变量
        Resource atom4 = model.createResource();
        atom4.addProperty(type, classAtomType);
        atom4.addProperty(classPred, anomaly);
        atom4.addProperty(arg1, varX);

        Resource swrlImp = model.createResource(RULE_IRI);
        RDFList bodyList = model.createList(atom1, atom2, atom3);
        RDFList headList = model.createList(atom4);
        swrlImp.addProperty(swrlBody, bodyList);
        swrlImp.addProperty(swrlHead, headList);
    }
}
