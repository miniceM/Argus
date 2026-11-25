package com.argus.web;

import com.argus.execution.LaunchComparisonService;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 同一 Agent 多次评测的横向对比。
 *
 * <p>用 POST 而不是 GET：对比参数是一组 id，且未来可能扩展"指定基线/字段筛选"，
 * 放 body 里比塞查询串更稳；它本身是只读计算，不产生副作用。
 */
@RestController
@RequestMapping("/api/v1/launch-comparisons")
public class ComparisonController {

    private final LaunchComparisonService comparisons;

    public ComparisonController(LaunchComparisonService comparisons) {
        this.comparisons = comparisons;
    }

    @PostMapping
    public Map<String, Object> compare(@RequestBody LaunchComparisonService.Request request) {
        return comparisons.compare(request);
    }
}
