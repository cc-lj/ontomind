package com.ontomind.shacl.controller;

import com.ontomind.common.response.Result;
import com.ontomind.shacl.model.ShaclConstraintRule;
import com.ontomind.shacl.model.ShaclGraphClass;
import com.ontomind.shacl.model.ShaclShape;
import com.ontomind.shacl.model.ShaclValidationResultDto;
import com.ontomind.shacl.model.ShaclViolation;
import com.ontomind.shacl.service.ShaclShapeService;
import com.ontomind.shacl.service.ShaclValidationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/shacl")
@RequiredArgsConstructor
@Tag(name = "SHACL 约束校验", description = "SHACL 形状管理与数据校验")
public class ShaclController {

    private final ShaclShapeService shapeService;
    private final ShaclValidationService validationService;

    // ============ 形状 CRUD ============

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/shapes")
    @Operation(summary = "创建 SHACL 形状")
    public Result<ShaclShape> create(@Valid @RequestBody ShaclShape shape) {
        return Result.success(shapeService.create(shape));
    }

    @GetMapping("/shapes")
    @Operation(summary = "查询 SHACL 形状（可选按 ontologyId 过滤）")
    public Result<List<ShaclShape>> findAll(@RequestParam(required = false) String ontologyId) {
        if (ontologyId != null && !ontologyId.isBlank()) {
            ShaclShape shape = shapeService.getByOntologyId(ontologyId);
            return Result.success(shape == null ? List.of() : List.of(shape));
        }
        return Result.success(shapeService.findAll());
    }

    @GetMapping("/shapes/{id}")
    @Operation(summary = "查询 SHACL 形状详情")
    public Result<ShaclShape> findById(@PathVariable String id) {
        return Result.success(shapeService.findById(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/shapes/{id}")
    @Operation(summary = "更新 SHACL 形状（版本 +1）")
    public Result<ShaclShape> update(@PathVariable String id, @Valid @RequestBody ShaclShape shape) {
        return Result.success(shapeService.update(id, shape));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/shapes/{id}")
    @Operation(summary = "删除 SHACL 形状")
    public Result<Void> delete(@PathVariable String id) {
        shapeService.delete(id);
        return Result.success();
    }

    // ============ 校验 ============

    @PostMapping("/validate/schema")
    @Operation(summary = "模式级校验（TBox，插入点 A）")
    public Result<ShaclValidationResultDto> validateSchema(@RequestBody Map<String, Object> body) {
        String ontologyId = str(body, "ontologyId");
        String shapesTtl = str(body, "shapesTtl");
        return Result.success(validationService.validateSchema(ontologyId, shapesTtl));
    }

    @PostMapping("/validate/instances")
    @Operation(summary = "实例级校验（ABox，插入点 B2）")
    public Result<ShaclValidationResultDto> validateInstances(@RequestBody Map<String, Object> body) {
        String graphUri = str(body, "graphUri");
        String ontologyId = str(body, "ontologyId");
        return Result.success(validationService.validateInstances(graphUri, ontologyId));
    }

    @PostMapping("/validate/ttl")
    @Operation(summary = "小文件预校验（B1，落库前）")
    public Result<ShaclValidationResultDto> validateTtl(@RequestBody Map<String, Object> body) {
        String graphUri = str(body, "graphUri");
        String ttlContent = str(body, "ttlContent");
        return Result.success(validationService.validateTtlString(graphUri, ttlContent));
    }

    // ============ 违规看板 ============

    @GetMapping("/violations")
    @Operation(summary = "违规看板查询（按 graphUri / ontology / severity 过滤）")
    public Result<List<ShaclViolation>> listViolations(
            @RequestParam(required = false) String graphUri,
            @RequestParam(required = false) String ontologyId,
            @RequestParam(required = false) String severity) {
        return Result.success(validationService.listViolations(graphUri, ontologyId, severity));
    }

    @PostMapping("/explain")
    @Operation(summary = "把 SHACL 形状 TTL 翻译成自然语言约束规则说明")
    public Result<List<ShaclConstraintRule>> explain(@RequestBody Map<String, Object> body) {
        String shapesTtl = str(body, "shapesTtl");
        return Result.success(validationService.explainConstraints(shapesTtl));
    }

    @PostMapping("/explain/graph")
    @Operation(summary = "把 SHACL 形状 TTL 解析成 UML 约束关系图结构")
    public Result<List<ShaclGraphClass>> explainGraph(@RequestBody Map<String, Object> body) {
        String shapesTtl = str(body, "shapesTtl");
        return Result.success(validationService.explainGraph(shapesTtl));
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
