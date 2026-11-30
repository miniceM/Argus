package com.argus.web;

import com.argus.bridge.model.LangfuseCredentials;
import com.argus.launch.LaunchService;
import com.argus.launch.model.CreateLaunchRequest;
import com.argus.launch.model.LaunchView;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 评测任务的冻结与查询。
 *
 * <p>Langfuse 连接来自 **Agent 级绑定**，创建评测不再要求逐个传凭据。
 * `X-Langfuse-*` 头仅作兜底（Agent 未绑定时使用，用于脚本/调试），不会回写 Agent。
 * 载荷里绝不回显密钥。
 */
@RestController
@RequestMapping("/api/v1")
public class LaunchController {

    private final LaunchService launches;

    public LaunchController(LaunchService launches) {
        this.launches = launches;
    }

    @PostMapping("/experiment-launches")
    @ResponseStatus(HttpStatus.CREATED)
    public LaunchView create(
            @RequestBody CreateLaunchRequest request,
            @RequestHeader(name = "X-Langfuse-Base-Url", required = false) String baseUrl,
            @RequestHeader(name = "X-Langfuse-Public-Key", required = false) String publicKey,
            @RequestHeader(name = "X-Langfuse-Secret-Key", required = false) String secretKey,
            @RequestHeader(name = "X-Langfuse-Project-Id", required = false) String projectId) {
        LangfuseCredentials credentials =
                ForwardedCredentials.from(baseUrl, publicKey, secretKey, projectId).credentials();
        return launches.create(request, credentials);
    }

    @GetMapping("/experiment-launches")
    public Map<String, Object> list() {
        List<LaunchView> items = launches.list();
        return Map.of("count", items.size(), "launches", items);
    }

    @GetMapping("/experiment-launches/{id}")
    public LaunchView get(@PathVariable String id) {
        return launches.get(id);
    }
}
