package com.ontomind.ontology.service.reasoning;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TBox 解析缓存回归测试（{@code parseTboxSchema} 解析一次 + 每个块只应用闭包）。
 *
 * <p>流式分块原来每个块都全量扫描 schema 解析 TBox 公理；改为入口解析一次后，
 * 必须保证：① 闭包结果与解析分开后仍正确；② 解析结果（含闭包缓存）跨块复用不会串块/丢推断。</p>
 */
class SwrlTboxCacheTest {

    private static final String NS = "http://ontomind.org/test#";

    private static Object invoke(String method, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = ReasoningService.class.getDeclaredMethod(method, paramTypes);
        m.setAccessible(true);
        return m.invoke(new ReasoningService(), args);
    }

    @Test
    void parsedTboxAppliesClassAndPropertyClosurePerBlockIndependently() throws Exception {
        // schema: A ⊑ B ⊑ C，p ⊑ q
        Resource a = ResourceFactory.createResource(NS + "A");
        Resource b = ResourceFactory.createResource(NS + "B");
        Resource c = ResourceFactory.createResource(NS + "C");
        org.apache.jena.rdf.model.Property p = ResourceFactory.createProperty(NS + "p");
        org.apache.jena.rdf.model.Property q = ResourceFactory.createProperty(NS + "q");
        Model schema = ModelFactory.createDefaultModel();
        schema.add(a, RDFS.subClassOf, b);
        schema.add(b, RDFS.subClassOf, c);
        schema.add(p, RDFS.subPropertyOf, q);

        Object tbox = invoke("parseTboxSchema", new Class[]{Model.class}, schema);
        Class<?> tboxClass = tbox.getClass();

        // 模拟两个不同的数据块：每个块独立物化，但共用同一份解析结果/闭包缓存
        Model block1 = ModelFactory.createDefaultModel();
        Resource i1 = block1.createResource(NS + "i1");
        block1.add(i1, RDF.type, a);
        block1.add(i1, p, block1.createResource(NS + "v1"));

        Model block2 = ModelFactory.createDefaultModel();
        Resource i2 = block2.createResource(NS + "i2");
        block2.add(i2, RDF.type, a);
        block2.add(i2, p, block2.createResource(NS + "v2"));

        invoke("materializeTboxInferences", new Class[]{Model.class, tboxClass}, block1, tbox);
        invoke("materializeTboxInferences", new Class[]{Model.class, tboxClass}, block2, tbox);

        assertClosure(block1, i1, b, c, q, NS + "v1");
        assertClosure(block2, i2, b, c, q, NS + "v2");
    }

    @Test
    void twoArgMaterializeStillEquivalent() throws Exception {
        Resource a = ResourceFactory.createResource(NS + "A2");
        Resource b = ResourceFactory.createResource(NS + "B2");
        Model schema = ModelFactory.createDefaultModel();
        schema.add(a, RDFS.subClassOf, b);

        Model base = ModelFactory.createDefaultModel();
        Resource inst = base.createResource(NS + "x2");
        base.add(inst, RDF.type, a);

        invoke("materializeTboxInferences", new Class[]{Model.class, Model.class}, base, schema);
        assertTrue(base.contains(inst, RDF.type, b), "2 参入口（内部现解析）仍应补出超类: " + base);
    }

    private static void assertClosure(Model block, Resource inst,
                                      Resource b, Resource c, org.apache.jena.rdf.model.Property q, String valueUri) {
        assertTrue(block.contains(inst, RDF.type, b), "应补出直接超类 B: " + block);
        assertTrue(block.contains(inst, RDF.type, c), "应补出传递超类 C: " + block);
        assertTrue(block.contains(inst, q, block.createResource(valueUri)),
                "应补出超属性 q（闭包缓存跨块复用后仍正确）: " + block);
    }
}
