package com.argus.web;

import com.argus.credentials.CredentialService;
import com.argus.credentials.model.CreateCredentialRequest;
import com.argus.credentials.model.CredentialView;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 凭据管理。
 *
 * <p>只进不出：创建时不回显 secret，列表不含密文，也没有"读取明文"的端点。
 * 明文只在服务端出站调用前于进程内解封。
 */
@RestController
@RequestMapping("/api/v1/credentials")
public class CredentialController {

    private final CredentialService service;

    public CredentialController(CredentialService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CredentialView create(@RequestBody CreateCredentialRequest request) {
        return service.create(request);
    }

    @GetMapping
    public Map<String, Object> list() {
        List<CredentialView> credentials = service.list();
        return Map.of("count", credentials.size(), "credentials", credentials);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        service.delete(id);
    }
}
