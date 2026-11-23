package com.datacollect.osdk;

import com.datacollect.common.BusinessException;
import com.datacollect.common.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class OsdkController {
    private final OsdkService osdkService;

    @Value("${dc.internal.token:dc-internal-secret-2026}")
    private String internalToken;

    public OsdkController(OsdkService osdkService) {
        this.osdkService = osdkService;
    }

    private void checkInternal(String token) {
        if (!internalToken.equals(token)) {
            throw new BusinessException(403, "Invalid internal token");
        }
    }

    // ==================== 用户态管理接口 (/api/osdk/**) ====================
    @GetMapping("/api/osdk/{ontologyId}/preview")
    public Result<Map<String, String>> preview(@PathVariable Long ontologyId) {
        return Result.ok(osdkService.generateOsdkFiles(ontologyId));
    }

    @GetMapping("/api/osdk/{ontologyId}/download")
    public ResponseEntity<byte[]> download(@PathVariable Long ontologyId) {
        Map<String, Object> ont = osdkService.resolveOntology(String.valueOf(ontologyId));
        byte[] zip = osdkService.generateOsdkZip(ontologyId);
        String filename = "osdk_" + ont.get("code") + ".zip";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(zip);
    }

    @PostMapping("/api/osdk/{ontologyId}/sandbox-run")
    public Result<Map<String, Object>> sandboxRun(@PathVariable Long ontologyId, @RequestBody Map<String, String> body) {
        return Result.ok(osdkService.runOsdkSandbox(ontologyId, body.getOrDefault("code", "")));
    }

    // ==================== 内部 OSDK / MCP 运行时接口 (/internal/osdk/**) ====================
    @GetMapping("/internal/osdk/meta/_all")
    public Result<List<Map<String, Object>>> allMeta(@RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.listAllOntologiesMeta());
    }

    @GetMapping("/internal/osdk/meta/{codeOrId}")
    public Result<Map<String, Object>> meta(@PathVariable String codeOrId, @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.getOntologyMetadata(codeOrId));
    }

    @GetMapping("/internal/osdk/{ontCode}/objects/{typeApi}/{pk}")
    public Result<Map<String, Object>> getObject(@PathVariable String ontCode, @PathVariable String typeApi,
                                                 @PathVariable String pk, @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.getObjectByPk(ontCode, typeApi, pk));
    }

    @PostMapping("/internal/osdk/{ontCode}/objects/{typeApi}/query")
    public Result<Map<String, Object>> queryObjects(@PathVariable String ontCode, @PathVariable String typeApi,
                                                    @RequestBody(required = false) Map<String, Object> spec,
                                                    @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.queryObjectsAdvanced(ontCode, typeApi, spec));
    }

    @PostMapping("/internal/osdk/{ontCode}/objects/{typeApi}")
    public Result<Map<String, Object>> createObject(@PathVariable String ontCode, @PathVariable String typeApi,
                                                    @RequestBody Map<String, Object> body,
                                                    @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.createObject(ontCode, typeApi, body));
    }

    @PutMapping("/internal/osdk/{ontCode}/objects/{typeApi}/{pk}")
    public Result<Map<String, Object>> updateObject(@PathVariable String ontCode, @PathVariable String typeApi,
                                                    @PathVariable String pk, @RequestBody Map<String, Object> body,
                                                    @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.updateObject(ontCode, typeApi, pk, body));
    }

    @DeleteMapping("/internal/osdk/{ontCode}/objects/{typeApi}/{pk}")
    public Result<Void> deleteObject(@PathVariable String ontCode, @PathVariable String typeApi,
                                     @PathVariable String pk, @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        osdkService.deleteObject(ontCode, typeApi, pk);
        return Result.ok();
    }

    @GetMapping("/internal/osdk/{ontCode}/links/{linkApi}")
    public Result<Map<String, Object>> queryLinks(@PathVariable String ontCode, @PathVariable String linkApi,
                                                  @RequestParam(defaultValue = "50") int limit,
                                                  @RequestParam(defaultValue = "0") int offset,
                                                  @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.queryLinks(ontCode, linkApi, limit, offset));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/internal/osdk/{ontCode}/unit-of-work")
    public Result<Map<String, Object>> commitUow(@PathVariable String ontCode,
                                                 @RequestBody Map<String, Object> body,
                                                 @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        List<Map<String, Object>> ops = (List<Map<String, Object>>) body.getOrDefault("operations", List.of());
        return Result.ok(osdkService.commitUnitOfWork(ontCode, ops));
    }

    @PostMapping("/internal/osdk/{ontCode}/actions/{actionCode}")
    public Result<Map<String, Object>> runAction(@PathVariable String ontCode, @PathVariable String actionCode,
                                                 @RequestBody(required = false) Map<String, Object> params,
                                                 @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.invokeActionByCode(ontCode, actionCode, params));
    }

    @PostMapping("/internal/osdk/{ontCode}/functions/{funcCode}")
    public Result<Map<String, Object>> runFunction(@PathVariable String ontCode, @PathVariable String funcCode,
                                                   @RequestBody(required = false) Map<String, Object> args,
                                                   @RequestHeader("X-Internal-Token") String token) {
        checkInternal(token);
        return Result.ok(osdkService.invokeFunctionByCode(ontCode, funcCode, args));
    }
}
