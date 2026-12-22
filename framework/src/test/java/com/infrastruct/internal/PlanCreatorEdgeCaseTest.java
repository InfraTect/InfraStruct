package com.infrastruct.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.infrastruct.spi.ChangeType;
import com.infrastruct.spi.CurrentResourceState;
import com.infrastruct.spi.DependencyDiff;
import com.infrastruct.spi.DesiredResourceState;
import com.infrastruct.spi.FieldDiff;
import com.infrastruct.spi.Kind;
import com.infrastruct.spi.OrderedResourceChangeSet;
import com.infrastruct.spi.ResourceChange;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * {@link PlanCreator} 의 경계 조건과 현재 동작을 고정하는 추가 테스트.
 *
 * <p>{@code [현재 동작]} 이 붙은 테스트는 "맞다"고 판단한 동작이 아니라 <b>지금 코드가 실제로 하는 일</b>을 기록한 것이다. 개선 후보로 논의한 뒤 동작을
 * 바꾸면 이 테스트도 함께 바꾼다.
 */
class PlanCreatorEdgeCaseTest {

    private static final Kind VPC = () -> "vpc";
    private static final Kind SUBNET = () -> "subnet";
    private static final Kind SERVER = () -> "server";

    private final PlanCreator planCreator = new PlanCreator();

    @Nested
    @DisplayName("createPlan: 실행 순서")
    class Ordering {

        @Test
        @DisplayName("다이아몬드 의존(d→b,c→a)은 a, b, c, d 순서가 된다")
        void diamondDependencyIsOrderedTopologically() {
            ResourceChange a = create(VPC, "a", List.of());
            ResourceChange b = create(SUBNET, "b", List.of("a"));
            ResourceChange c = create(SUBNET, "c", List.of("a"));
            ResourceChange d = create(SERVER, "d", List.of("b", "c"));

            OrderedResourceChangeSet result = planCreator.createPlan(changes(d, c, b, a));

            assertThat(ids(result)).containsExactly("a", "b", "c", "d");
        }

        @Test
        @DisplayName("같은 의존이 목록에 두 번 있어도 정렬이 막히지 않는다")
        void duplicatedDependencyEntryDoesNotBlockOrdering() {
            ResourceChange vpc = create(VPC, "vpc", List.of());
            ResourceChange subnet = create(SUBNET, "subnet", List.of("vpc", "vpc"));

            OrderedResourceChangeSet result = planCreator.createPlan(changes(subnet, vpc));

            assertThat(result.diffs()).containsExactly(vpc, subnet);
        }

        @Test
        @DisplayName("입력 순서를 아무리 섞어도 같은 계획이 나온다 (결정성)")
        void planIsDeterministicRegardlessOfInputOrder() {
            List<ResourceChange> input =
                    new ArrayList<>(
                            List.of(
                                    create(VPC, "vpc", List.of()),
                                    create(SUBNET, "subnet-a", List.of("vpc")),
                                    create(SUBNET, "subnet-b", List.of("vpc")),
                                    create(SERVER, "web", List.of("subnet-a")),
                                    create(SERVER, "api", List.of("subnet-b")),
                                    delete(SERVER, "old-batch", List.of("old-subnet")),
                                    delete(SUBNET, "old-subnet", List.of("vpc"))));
            List<String> expected = ids(planCreator.createPlan(new ResourceChangeSet(input)));

            Random random = new Random(42);
            for (int round = 0; round < 50; round++) {
                Collections.shuffle(input, random);
                assertThat(ids(planCreator.createPlan(new ResourceChangeSet(input))))
                        .containsExactlyElementsOf(expected);
            }
            assertThat(expected)
                    .containsExactly(
                            "vpc", "subnet-a", "subnet-b", "api", "web", "old-batch", "old-subnet");
        }

        @Test
        @DisplayName("UPDATE 가 새로 생기는 자원을 의존하면 CREATE 뒤에 온다")
        void updateWaitsForNewlyCreatedDependency() {
            ResourceChange newSubnet = create(SUBNET, "subnet-b", List.of());
            ResourceChange server = update(SERVER, "web", List.of("subnet-a"), List.of("subnet-b"));
            ResourceChange oldSubnet = delete(SUBNET, "subnet-a", List.of());

            OrderedResourceChangeSet result =
                    planCreator.createPlan(changes(oldSubnet, server, newSubnet));

            assertThat(result.diffs()).containsExactly(newSubnet, server, oldSubnet);
        }

        @Test
        @DisplayName("삭제 대상이 삭제되지 않는 자원을 의존해도 정렬을 막지 않는다")
        void deleteDependingOnSurvivingResourceIsNotBlocked() {
            ResourceChange subnet = delete(SUBNET, "subnet", List.of("vpc-that-stays"));

            OrderedResourceChangeSet result = planCreator.createPlan(changes(subnet));

            assertThat(result.diffs()).containsExactly(subnet);
        }

        @Test
        @DisplayName("긴 의존 사슬(3,000개)도 재귀 없이 정렬된다")
        void longDependencyChainIsOrdered() {
            int size = 3_000;
            List<ResourceChange> input = new ArrayList<>();
            for (int i = size - 1; i >= 0; i--) {
                List<String> deps = i == 0 ? List.of() : List.of(id(i - 1));
                input.add(create(SUBNET, id(i), deps));
            }

            OrderedResourceChangeSet result = planCreator.createPlan(new ResourceChangeSet(input));

            assertThat(result.diffs()).hasSize(size);
            assertThat(ids(result).get(0)).isEqualTo(id(0));
            assertThat(ids(result).get(size - 1)).isEqualTo(id(size - 1));
        }

        private static String id(int i) {
            return String.format("r%05d", i);
        }
    }

    @Nested
    @DisplayName("createPlan: 실패")
    class Failures {

        @Test
        @DisplayName("자기 자신을 의존하는 upsert 는 순환으로 거부된다")
        void selfDependencyIsRejected() {
            ResourceChange self = create(VPC, "vpc", List.of("vpc"));

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> planCreator.createPlan(changes(self)))
                    .withMessageContaining("순환");
        }

        @Test
        @DisplayName("[현재 동작] 순환 에러 메시지에는 어떤 자원이 순환인지 나오지 않는다")
        void cycleMessageDoesNotNameResources() {
            ResourceChange a = create(VPC, "alpha", List.of("bravo"));
            ResourceChange b = create(VPC, "bravo", List.of("alpha"));

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> planCreator.createPlan(changes(a, b)))
                    .withMessageNotContaining("alpha")
                    .withMessageNotContaining("bravo");
        }

        @Test
        @DisplayName("[현재 동작] 같은 logicalId 의 DELETE+CREATE(교체)는 중복으로 거부된다")
        void replaceAsDeletePlusCreateIsRejectedAsDuplicate() {
            ResourceChange oldOne = delete(VPC, "main", List.of());
            ResourceChange newOne = create(SUBNET, "main", List.of());

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> planCreator.createPlan(changes(oldOne, newOne)))
                    .withMessageContaining("main");
        }

        @Test
        @DisplayName("[현재 동작] 렌더링은 순환을 검사하지 않아, 계획은 보이지만 createPlan 은 실패한다")
        void renderSucceedsEvenWhenCreatePlanFailsOnCycle() {
            ResourceChangeSet cyclic =
                    changes(
                            create(VPC, "alpha", List.of("bravo")),
                            create(VPC, "bravo", List.of("alpha")));

            assertThat(planCreator.renderExternalPlan(cyclic)).contains("Plan: 2 to create");
            assertThatIllegalArgumentException().isThrownBy(() -> planCreator.createPlan(cyclic));
        }
    }

    @Nested
    @DisplayName("renderExternalPlan: 사용자 출력")
    class Rendering {

        @Test
        @DisplayName("[현재 동작] 숫자·boolean 도 따옴표로 감싸 문자열처럼 보인다")
        void scalarValuesAreAllQuoted() {
            String result =
                    planCreator.renderExternalPlan(
                            changes(
                                    create(
                                            SERVER,
                                            "web",
                                            Map.of("port", 22L, "public", true),
                                            List.of())));

            assertThat(result).contains("port = \"22\"").contains("public = \"true\"");
        }

        @Test
        @DisplayName("[현재 동작] 중첩 Map 은 toString 결과가 따옴표 안에 그대로 찍힌다")
        void nestedMapIsRenderedWithToString() {
            String result =
                    planCreator.renderExternalPlan(
                            changes(
                                    create(
                                            SERVER,
                                            "web",
                                            Map.of("tags", Map.of("env", "dev")),
                                            List.of())));

            assertThat(result).contains("tags = \"{env=dev}\"");
        }

        @Test
        @DisplayName("[현재 동작] 비밀 값도 가리지 않고 그대로 출력된다")
        void secretValuesAreNotMasked() {
            String result =
                    planCreator.renderExternalPlan(
                            changes(
                                    create(
                                            SERVER,
                                            "db",
                                            Map.of("password", "P@ssw0rd!"),
                                            List.of())));

            assertThat(result).contains("password = \"P@ssw0rd!\"");
        }

        @Test
        @DisplayName("[현재 동작] 값 안의 줄바꿈이 그대로 출력돼 계획 줄이 깨진다")
        void newlineInsideValueBreaksPlanLayout() {
            String result =
                    planCreator.renderExternalPlan(
                            changes(
                                    create(
                                            SERVER,
                                            "web",
                                            Map.of("userData", "line1\nline2"),
                                            List.of())));

            assertThat(result).contains("userData = \"line1\nline2\"");
        }

        @Test
        @DisplayName("[현재 동작] CREATE 출력에는 의존 관계가 나오지 않는다")
        void createDoesNotShowDependencies() {
            String result =
                    planCreator.renderExternalPlan(
                            changes(
                                    create(
                                            SUBNET,
                                            "subnet",
                                            Map.of("cidr", "10.0.1.0/24"),
                                            List.of("vpc"))));

            assertThat(result).contains("+ subnet.subnet").doesNotContain("vpc");
        }

        @Test
        @DisplayName("필드 추가·삭제는 null 로 표시된다")
        void addedAndRemovedFieldsRenderAsNull() {
            ResourceChange change =
                    new ResourceChange(
                            ChangeType.UPDATE,
                            current(SERVER, "web", Map.of("old", "x"), List.of()),
                            desired(SERVER, "web", Map.of("new", "y"), List.of()),
                            List.of(
                                    new FieldDiff("new", null, "y", ChangeType.CREATE),
                                    new FieldDiff("old", "x", null, ChangeType.DELETE)),
                            List.of());

            String result = planCreator.renderExternalPlan(changes(change));

            assertThat(result)
                    .contains("      new: null -> \"y\"\n")
                    .contains("      old: \"x\" -> null\n");
        }

        @Test
        @DisplayName("의존성만 바뀐 UPDATE 는 depends_on 줄만 출력한다")
        void dependencyOnlyUpdateRendersDependsOnLine() {
            ResourceChange change =
                    new ResourceChange(
                            ChangeType.UPDATE,
                            current(SERVER, "web", Map.of(), List.of("subnet-a")),
                            desired(SERVER, "web", Map.of(), List.of("subnet-b")),
                            List.of(),
                            List.of(
                                    new DependencyDiff(
                                            "subnet-b", null, "subnet-b", ChangeType.CREATE),
                                    new DependencyDiff(
                                            "subnet-a", "subnet-a", null, ChangeType.DELETE)));

            String result = planCreator.renderExternalPlan(changes(change));

            assertThat(result)
                    .isEqualTo(
                            """
                            InfraStruct execution plan:
                              (+ create, ~ update, - delete)

                              ~ server.web
                                  depends_on = {subnet-a: subnet-a -> null, subnet-b: null -> subnet-b}

                            Plan: 0 to create, 1 to update, 0 to delete.
                            """);
        }

        @Test
        @DisplayName("DELETE 는 config 가 있어도 헤더 한 줄만 출력한다")
        void deleteRendersOnlyHeader() {
            ResourceChange change =
                    new ResourceChange(
                            ChangeType.DELETE,
                            current(VPC, "vpc", Map.of("cidr", "10.0.0.0/16"), List.of()),
                            null,
                            List.of(),
                            List.of());

            String result = planCreator.renderExternalPlan(changes(change));

            assertThat(result).contains("  - vpc.vpc\n").doesNotContain("cidr");
        }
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

    private static ResourceChangeSet changes(ResourceChange... changes) {
        return new ResourceChangeSet(List.of(changes));
    }

    private static ResourceChange create(Kind kind, String logicalId, List<String> dependencies) {
        return create(kind, logicalId, Map.of(), dependencies);
    }

    private static ResourceChange create(
            Kind kind, String logicalId, Map<String, Object> config, List<String> dependencies) {
        return new ResourceChange(
                ChangeType.CREATE,
                null,
                desired(kind, logicalId, config, dependencies),
                List.of(),
                List.of());
    }

    private static ResourceChange delete(Kind kind, String logicalId, List<String> dependencies) {
        return new ResourceChange(
                ChangeType.DELETE,
                current(kind, logicalId, Map.of(), dependencies),
                null,
                List.of(),
                List.of());
    }

    private static ResourceChange update(
            Kind kind, String logicalId, List<String> before, List<String> after) {
        return new ResourceChange(
                ChangeType.UPDATE,
                current(kind, logicalId, Map.of(), before),
                desired(kind, logicalId, Map.of(), after),
                List.of(),
                List.of());
    }

    private static DesiredResourceState desired(
            Kind kind, String logicalId, Map<String, Object> config, List<String> dependencies) {
        return new DesiredResourceState(kind, logicalId, config, dependencies, Set.of());
    }

    private static CurrentResourceState current(
            Kind kind, String logicalId, Map<String, Object> config, List<String> dependencies) {
        return new CurrentResourceState(
                kind, logicalId, config, dependencies, Set.of(), "physical-" + logicalId);
    }
}
