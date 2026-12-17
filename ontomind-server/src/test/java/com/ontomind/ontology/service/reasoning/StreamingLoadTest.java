package com.ontomind.ontology.service.reasoning;

import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Property;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 流式加载等价性测试。
 *
 * 验证 streamTtlIntoDataset（经 loadTtlIntoTdb2 的 skipReasoning 路径）写入 TDB2 的结果：
 * 1. 三元组数量正确；
 * 2. 小数兜底修复（integer 含小数点 → decimal）与 sink 逻辑一致；
 * 3. 无小数的 integer 保持不变。
 */
class StreamingLoadTest {

    private static final String XSD_INTEGER = "http://www.w3.org/2001/XMLSchema#integer";
    private static final String XSD_DECIMAL = "http://www.w3.org/2001/XMLSchema#decimal";
    private static final String XSD_DATETIME = "http://www.w3.org/2001/XMLSchema#dateTime";
    private static final String XSD_DATE = "http://www.w3.org/2001/XMLSchema#date";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
    private static final String TENANT = "default";

    private static String storagePath;
    private static Tdb2TenantManager tenantManager;
    private static Dataset dataset;

    @BeforeAll
    static void setUp() throws Exception {
        storagePath = Files.createTempDirectory("tdb2-stream-test-").toString();
        tenantManager = new Tdb2TenantManager(storagePath);
        dataset = tenantManager.getDataset(TENANT);
    }

    @AfterAll
    static void tearDown() {
        tenantManager.closeAll();
        deleteRecursive(new File(storagePath));
    }

    private static void deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        file.delete();
    }

    private static ReasoningService newServiceWithManager(Tdb2TenantManager manager) throws Exception {
        ReasoningService svc = new ReasoningService();
        Field f = ReasoningService.class.getDeclaredField("tenantManager");
        f.setAccessible(true);
        f.set(svc, manager);
        return svc;
    }

    @Test
    void streamingLoad_writesTriplesAndFixesDecimalLiterals() throws Exception {
        String graphUri = "http://example.org/graph";
        String ttl = "@prefix : <http://example.org#> .\n"
                + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
                + ":a a :Person .\n"
                + ":a :age \"30\"^^xsd:integer .\n"
                + ":a :price \"19.99\"^^xsd:integer .\n"
                + ":b a :Person .\n";

        ReasoningService svc = newServiceWithManager(tenantManager);

        long triples = svc.loadTtlIntoTdb2(TENANT, ttl, graphUri, true, true, null);
        assertEquals(4, triples, "流式加载应写入 4 条三元组");

        dataset.begin(ReadWrite.READ);
        try {
            Model m = dataset.getNamedModel(graphUri);
            assertEquals(4, m.size(), "命名图应有 4 条三元组");

            Resource a = m.getResource("http://example.org#a");
            Property age = m.getProperty("http://example.org#age");
            Property price = m.getProperty("http://example.org#price");

            assertEquals(XSD_INTEGER,
                    m.getProperty(a, age).getObject().asLiteral().getDatatypeURI(),
                    "\"30\" 无小数点，应保持 xsd:integer");
            assertEquals(XSD_DECIMAL,
                    m.getProperty(a, price).getObject().asLiteral().getDatatypeURI(),
                    "\"19.99\" 含小数点，应修复为 xsd:decimal");
        } finally {
            dataset.end();
        }
    }

    /**
     * 端到端验证「本体声明 xsd:dateTime → 落库仍是 xsd:dateTime」（历史 bug：无时区被降级成 xsd:string）。
     * 同时验证空格分隔时间被规范化、date 保留、非法 double 降级字符串。
     */
    @Test
    void streamingLoad_preservesTemporalDatatypes() throws Exception {
        String graphUri = "http://example.org/graph-temporal";
        String ttl = "@prefix : <http://example.org#> .\n"
                + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
                + ":a a :Reading .\n"
                + ":a :ts  \"2026-11-21T00:00:00\"^^xsd:dateTime .\n"
                + ":a :ts2 \"2026-11-21 00:00:00\"^^xsd:dateTime .\n"
                + ":a :d   \"2026-11-21\"^^xsd:date .\n"
                + ":a :bad \"12%\"^^xsd:double .\n";

        ReasoningService svc = newServiceWithManager(tenantManager);
        svc.loadTtlIntoTdb2(TENANT, ttl, graphUri, true, true, null);

        dataset.begin(ReadWrite.READ);
        try {
            Model m = dataset.getNamedModel(graphUri);
            Resource a = m.getResource("http://example.org#a");

            Literal ts = m.getProperty(a, m.getProperty("http://example.org#ts")).getLiteral();
            assertEquals(XSD_DATETIME, ts.getDatatypeURI(), "无时区本地时间必须保持 xsd:dateTime");
            assertEquals("2026-11-21T00:00:00", ts.getLexicalForm());

            Literal ts2 = m.getProperty(a, m.getProperty("http://example.org#ts2")).getLiteral();
            assertEquals(XSD_DATETIME, ts2.getDatatypeURI());
            assertEquals("2026-11-21T00:00:00", ts2.getLexicalForm(), "空格分隔应规范化为 T");

            Literal d = m.getProperty(a, m.getProperty("http://example.org#d")).getLiteral();
            assertEquals(XSD_DATE, d.getDatatypeURI());

            Literal bad = m.getProperty(a, m.getProperty("http://example.org#bad")).getLiteral();
            assertEquals(XSD_STRING, bad.getDatatypeURI(), "非法 double 应降级字符串而不是带毒落库");
        } finally {
            dataset.end();
        }
    }
}
