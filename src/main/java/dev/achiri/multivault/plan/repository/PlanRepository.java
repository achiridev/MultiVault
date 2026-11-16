package dev.achiri.multivault.plan.repository;

import dev.achiri.multivault.plan.model.Plan;
import dev.achiri.multivault.plan.model.PlanCode;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PlanRepository extends JpaRepository<Plan, UUID> {

    Optional<Plan> findByCodeAndIsActiveTrue(PlanCode code);

    List<Plan> findByIsActiveTrue();
}
