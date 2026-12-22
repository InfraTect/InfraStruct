package com.infrastruct.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.infrastruct.spi.ChangeType;
import com.infrastruct.spi.CurrentResourceState;
import com.infrastruct.spi.CurrentResources;
import com.infrastruct.spi.DesiredResourceState;
import com.infrastruct.spi.DesiredResources;
import com.infrastruct.spi.Kind;
import com.infrastruct.spi.OrderedResourceChangeSet;
import com.infrastruct.spi.ResourceChange;
import com.infrastruct.spi.ValidationResult;
import com.infrastruct.spi.Validator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 사용자 시나리오 단위로 {@code validate → compare → plan} 을 이어 붙여 본다.
 *
 * <p>{@code InfraStruct.run()} 이 아직 비어 있어 실제 진입점으로는 돌릴 수 없다. 그래서 run() 이 하게 될 일을 테스트가 대신 순서대로 호출한다.
 * 사용자가 "이렇게 바꾸면 화면에 무엇이 뜨는가"를 확인하는 것이 목적이다.
 *
 * <p>{@code [현재 동작]} 이 붙은 테스트는 개선 후보다.
 */
class PlanPipelineScenarioTest {

    private enum NcpKind implements Kind {
        VPC,
        SUBNET,
        SERVER;

        @Override
        public String value() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final Validator validator = new Validator() {};
    private final Comparator comparator = new Comparator();
    private final PlanCreator planCreator = new PlanCreator();

    /** run() 이 할 일을 흉내 낸 결과 묶음. */
    private record Outcome(
            ValidationResult validation, OrderedResourceChangeSet plan, String screen) {}

    private Outcome run(List<DesiredResourceState> desired, List<CurrentResourceState> current) {
        DesiredResources desiredResources = new DesiredResources(desired);
        ValidationResult validation = validator.validate(desiredResources);
        ResourceChangeSet changes =
                comparator.compare(desiredResources, new CurrentResources(current));
        return new Outcome(
                validation,
                planCreator.createPlan(changes),
                planCreator.renderExternalPlan(changes));
    }

    @Test
    @DisplayName(
            "[현재 동작] 첫 배포: 실행은 VPC → Subnet → Server 순인데, 화면은 이름 사전순(subnet, vpc, web)이라 실행 순서와 다르다")
    void firstDeployment() {
        Outcome outcome =
                run(
                        List.of(
                                desired(NcpKind.SERVER, "web", Map.of("spec", "s2-g3"), "subnet"),
                                desired(
                                        NcpKind.SUBNET,
                                        "subnet",
                                        Map.of("cidr", "10.0.1.0/24"),
                                        "vpc"),
                                desired(NcpKind.VPC, "vpc", Map.of("cidr", "10.0.0.0/16"))),
                        List.of());

        assertThat(outcome.validation().isValid()).isTrue();
        assertThat(ids(outcome.plan())).containsExactly("vpc", "subnet", "web");
        assertThat(outcome.screen())
                .isEqualTo(
                        """
                        InfraStruct execution plan:
                          (+ create, ~ update, - delete)

                          + subnet.subnet
                              cidr = "10.0.1.0/24"

                          + vpc.vpc
                              cidr = "10.0.0.0/16"

                          + server.web
                              spec = "s2-g3"

                        Plan: 3 to create, 0 to update, 0 to delete.
                        """);
    }

    @Test
    @DisplayName("아무것도 안 바꾸고 다시 실행하면 변경 없음")
    void rerunWithoutChangesIsNoOp() {
        Outcome outcome =
                run(
                        List.of(desired(NcpKind.VPC, "vpc", Map.of("cidr", "10.0.0.0/16"))),
                        List.of(current(NcpKind.VPC, "vpc", Map.of("cidr", "10.0.0.0/16"))));

        assertThat(outcome.plan().diffs()).isEmpty();
        assertThat(outcome.screen()).isEqualTo("No changes. Infrastructure is up-to-date.");
    }

    @Test
    @DisplayName("서버를 새 서브넷으로 옮기면: 새 서브넷 생성 → 서버 수정 → 옛 서브넷 삭제")
    void moveServerToNewSubnet() {
        Outcome outcome =
                run(
                        List.of(
                                desired(NcpKind.VPC, "vpc", Map.of()),
                                desired(NcpKind.SUBNET, "subnet-b", Map.of(), "vpc"),
                                desired(NcpKind.SERVER, "web", Map.of(), "subnet-b")),
                        List.of(
                                current(NcpKind.VPC, "vpc", Map.of()),
                                current(NcpKind.SUBNET, "subnet-a", Map.of(), "vpc"),
                                current(NcpKind.SERVER, "web", Map.of(), "subnet-a")));

        assertThat(types(outcome.plan()))
                .containsExactly(ChangeType.CREATE, ChangeType.UPDATE, ChangeType.DELETE);
        assertThat(ids(outcome.plan())).containsExactly("subnet-b", "web", "subnet-a");
        assertThat(outcome.screen())
                .contains(
                        "~ server.web\n      depends_on = {subnet-a: subnet-a -> null, subnet-b: null -> subnet-b}");
    }

    @Test
    @DisplayName("[현재 동작] 상태 파일의 Long 22 와 코드의 Integer 22 가 달라 매번 UPDATE 가 뜬다 (유령 diff)")
    void integerVersusLongProducesGhostUpdate() {
        Outcome outcome =
                run(
                        List.of(desired(NcpKind.SERVER, "web", Map.of("port", 22))),
                        List.of(current(NcpKind.SERVER, "web", Map.of("port", 22L))));

        assertThat(types(outcome.plan())).containsExactly(ChangeType.UPDATE);
        assertThat(outcome.screen()).contains("port: \"22\" -> \"22\"");
    }

    @Test
    @DisplayName("[현재 동작] 같은 이름으로 종류(kind)만 바꾸면 아무 변경도 감지하지 못한다")
    void kindChangeWithSameConfigIsInvisible() {
        Outcome outcome =
                run(
                        List.of(desired(NcpKind.SUBNET, "main", Map.of("cidr", "10.0.0.0/16"))),
                        List.of(current(NcpKind.VPC, "main", Map.of("cidr", "10.0.0.0/16"))));

        assertThat(outcome.plan().diffs()).isEmpty();
        assertThat(outcome.screen()).isEqualTo("No changes. Infrastructure is up-to-date.");
    }

    @Test
    @DisplayName("[현재 동작] 아직 참조 중인 서브넷을 코드에서 지워도 검증을 통과하고 삭제가 계획된다")
    void deletingStillReferencedResourcePassesValidation() {
        Outcome outcome =
                run(
                        List.of(desired(NcpKind.SERVER, "web", Map.of(), "subnet")),
                        List.of(
                                current(NcpKind.SUBNET, "subnet", Map.of()),
                                current(NcpKind.SERVER, "web", Map.of(), "subnet")));

        assertThat(outcome.validation().isValid()).isTrue();
        assertThat(ids(outcome.plan())).containsExactly("subnet");
        assertThat(outcome.screen()).contains("- subnet.subnet");
    }

    @Test
    @DisplayName("순환 의존은 Validator 가 위반으로 알려 주고, 검증을 건너뛰면 PlanCreator 가 예외로 멈춘다")
    void cycleIsCaughtByValidatorBeforePlanCreator() {
        DesiredResources desired =
                new DesiredResources(
                        List.of(
                                desired(NcpKind.SERVER, "web", Map.of(), "web-2"),
                                desired(NcpKind.SERVER, "web-2", Map.of(), "web")));

        ValidationResult validation = validator.validate(desired);
        ResourceChangeSet changes = comparator.compare(desired, new CurrentResources(List.of()));

        assertThat(validation.isValid()).isFalse();
        assertThat(validation.violations().get(0).message()).contains("web -> web-2 -> web");
        assertThatIllegalArgumentException().isThrownBy(() -> planCreator.createPlan(changes));
    }

    private static List<String> ids(OrderedResourceChangeSet plan) {
        return plan.diffs().stream()
                .map(
                        c ->
                                c.type() == ChangeType.DELETE
                                        ? c.before().logicalId()
                                        : c.after().logicalId())
                .toList();
    }

    private static List<ChangeType> types(OrderedResourceChangeSet plan) {
        return plan.diffs().stream().map(ResourceChange::type).toList();
    }

    private static DesiredResourceState desired(
            Kind kind, String logicalId, Map<String, Object> config, String... dependencies) {
        return new DesiredResourceState(kind, logicalId, config, List.of(dependencies), Set.of());
    }

    private static CurrentResourceState current(
            Kind kind, String logicalId, Map<String, Object> config, String... dependencies) {
        return new CurrentResourceState(
                kind, logicalId, config, List.of(dependencies), Set.of(), "ncp-" + logicalId);
    }
}
