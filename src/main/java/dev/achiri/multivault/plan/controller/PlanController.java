package dev.achiri.multivault.plan.controller;

import dev.achiri.multivault.plan.dto.PlanResponse;
import dev.achiri.multivault.plan.repository.PlanRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/plans")
@RequiredArgsConstructor
public class PlanController {

    private final PlanRepository planRepository;

    @GetMapping
    public ResponseEntity<List<PlanResponse>> list() {
        List<PlanResponse> plans = planRepository.findByIsActiveTrue().stream()
                .map(plan -> new PlanResponse(
                        plan.getId(),
                        plan.getCode(),
                        plan.getName(),
                        plan.getPriceCents(),
                        plan.getMaxStorageBytes(),
                        plan.getMaxUsers(),
                        plan.getMaxRequestsPerMinute()))
                .toList();
        return ResponseEntity.ok(plans);
    }
}
