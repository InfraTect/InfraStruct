package com.infrastruct.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.infrastruct.spi.ChangeType;
import com.infrastruct.spi.CurrentResourceState;
import com.infrastruct.spi.CurrentResources;
import com.infrastruct.spi.DependencyDiff;
import com.infrastruct.spi.DesiredResourceState;
import com.infrastruct.spi.DesiredResources;
import com.infrastruct.spi.FieldDiff;
import com.infrastruct.spi.Kind;
import com.infrastruct.spi.ResourceChange;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ComparatorTest {

    private static final Kind TEST_KIND = () -> "test-kind";

    private final Comparator comparator = new Comparator();

    @Test
    void resourceOnlyInDesiredIsCreate() {
        DesiredResourceState desired =
                desired("vpc.myVpc", Map.of("cidrBlock", "10.0.0.0/16"), List.of());

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)), new CurrentResources(List.of()));

        assertThat(result.diffs()).hasSize(1);
        ResourceChange change = result.diffs().get(0);
        assertThat(change.type()).isEqualTo(ChangeType.CREATE);
        assertThat(change.before()).isNull();
        assertThat(change.after()).isEqualTo(desired);
        assertThat(change.fieldDiffs()).isEmpty();
        assertThat(change.dependencyDiffs()).isEmpty();
    }

    @Test
    void resourceOnlyInCurrentIsDelete() {
        CurrentResourceState current =
                current("ec2.oldEc2", Map.of("ami", "ubuntu"), List.of(), "i-12345");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of()), new CurrentResources(List.of(current)));

        assertThat(result.diffs()).hasSize(1);
        ResourceChange change = result.diffs().get(0);
        assertThat(change.type()).isEqualTo(ChangeType.DELETE);
        assertThat(change.before()).isEqualTo(current);
        assertThat(change.after()).isNull();
        assertThat(change.fieldDiffs()).isEmpty();
        assertThat(change.dependencyDiffs()).isEmpty();
    }

    @Test
    void identicalResourceProducesNoChange() {
        DesiredResourceState desired =
                desired("vpc.myVpc", Map.of("cidrBlock", "10.0.0.0/16"), List.of());
        CurrentResourceState current =
                current("vpc.myVpc", Map.of("cidrBlock", "10.0.0.0/16"), List.of(), "vpc-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).isEmpty();
    }

    @Test
    void changedFieldValueProducesUpdateWithFieldDiff() {
        DesiredResourceState desired =
                desired("vpc.myVpc", Map.of("cidrBlock", "10.0.0.0/20"), List.of());
        CurrentResourceState current =
                current("vpc.myVpc", Map.of("cidrBlock", "10.0.0.0/16"), List.of(), "vpc-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).hasSize(1);
        ResourceChange change = result.diffs().get(0);
        assertThat(change.type()).isEqualTo(ChangeType.UPDATE);
        assertThat(change.fieldDiffs())
                .containsExactly(
                        new FieldDiff(
                                "cidrBlock", "10.0.0.0/16", "10.0.0.0/20", ChangeType.UPDATE));
        assertThat(change.dependencyDiffs()).isEmpty();
    }

    @Test
    void addedAndRemovedConfigKeysProduceCreateAndDeleteFieldDiffs() {
        DesiredResourceState desired =
                desired("subnet.mySubnet", Map.of("mapPublicIp", true), List.of());
        CurrentResourceState current =
                current(
                        "subnet.mySubnet",
                        Map.of("cidrBlock", "10.0.1.0/24"),
                        List.of(),
                        "subnet-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).hasSize(1);
        assertThat(result.diffs().get(0).fieldDiffs())
                .containsExactlyInAnyOrder(
                        new FieldDiff("cidrBlock", "10.0.1.0/24", null, ChangeType.DELETE),
                        new FieldDiff("mapPublicIp", null, true, ChangeType.CREATE));
    }

    @Test
    void addedAndRemovedDependenciesProduceDependencyDiffs() {
        DesiredResourceState desired = desired("subnet.mySubnet", Map.of(), List.of("vpc.newVpc"));
        CurrentResourceState current =
                current("subnet.mySubnet", Map.of(), List.of("vpc.oldVpc"), "subnet-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).hasSize(1);
        assertThat(result.diffs().get(0).dependencyDiffs())
                .containsExactlyInAnyOrder(
                        new DependencyDiff("vpc.oldVpc", "vpc.oldVpc", null, ChangeType.DELETE),
                        new DependencyDiff("vpc.newVpc", null, "vpc.newVpc", ChangeType.CREATE));
    }

    @Test
    void mixOfCreateUpdateDeleteAreAllReported() {
        DesiredResourceState createdVpc =
                desired("vpc.newVpc", Map.of("cidrBlock", "10.0.0.0/16"), List.of());
        DesiredResourceState updatedSubnet =
                desired("subnet.mySubnet", Map.of("cidrBlock", "10.0.1.0/25"), List.of());
        CurrentResourceState currentSubnet =
                current(
                        "subnet.mySubnet",
                        Map.of("cidrBlock", "10.0.1.0/24"),
                        List.of(),
                        "subnet-1");
        CurrentResourceState deletedEc2 =
                current("ec2.oldEc2", Map.of("ami", "ubuntu"), List.of(), "i-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(createdVpc, updatedSubnet)),
                        new CurrentResources(List.of(currentSubnet, deletedEc2)));

        assertThat(result.diffs())
                .extracting(ResourceChange::type)
                .containsExactlyInAnyOrder(ChangeType.CREATE, ChangeType.UPDATE, ChangeType.DELETE);
    }

    @Test
    void duplicateLogicalIdInDesiredThrows() {
        DesiredResourceState first =
                desired("vpc.myVpc", Map.of("cidrBlock", "10.0.0.0/16"), List.of());
        DesiredResourceState duplicate =
                desired("vpc.myVpc", Map.of("cidrBlock", "10.0.1.0/16"), List.of());

        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                comparator.compare(
                                        new DesiredResources(List.of(first, duplicate)),
                                        new CurrentResources(List.of())));
    }

    @Test
    void nullLogicalIdInCurrentThrows() {
        CurrentResourceState current = current(null, Map.of(), List.of(), "vpc-1");

        assertThatNullPointerException()
                .isThrownBy(
                        () ->
                                comparator.compare(
                                        new DesiredResources(List.of()),
                                        new CurrentResources(List.of(current))));
    }

    @Test
    void reorderedDependenciesProduceNoChange() {
        DesiredResourceState desired =
                desired("server.myServer", Map.of(), List.of("subnet.mySubnet", "acg.myAcg"));
        CurrentResourceState current =
                current(
                        "server.myServer",
                        Map.of(),
                        List.of("acg.myAcg", "subnet.mySubnet"),
                        "server-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).isEmpty();
    }

    // 현재 동작을 기록한다. Comparator 는 값을 정규화하지 않으므로 desired 도 정수를 Long 으로 넘겨야 한다
    // (CONVENTIONS 9.3). 지키지 않으면 값이 같아도 UPDATE 가 나온다.
    @Test
    void integerAndLongOfSameValueProduceUpdate() {
        DesiredResourceState desired = desired("acg.myAcg", Map.of("port", 22), List.of());
        CurrentResourceState current =
                current("acg.myAcg", Map.of("port", 22L), List.of(), "acg-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).hasSize(1);
        ResourceChange change = result.diffs().get(0);
        assertThat(change.type()).isEqualTo(ChangeType.UPDATE);
        assertThat(change.fieldDiffs())
                .containsExactly(new FieldDiff("port", 22L, 22, ChangeType.UPDATE));
    }

    // 현재 동작을 기록한다. Comparator 는 kind 를 비교하지 않아 종류만 바뀐 자원을 놓친다.
    // 처리 방식(에러 또는 교체)이 정해지면 기대값을 함께 바꾼다.
    @Test
    void kindChangeWithSameConfigIsNotDetected() {
        Kind otherKind = () -> "other-kind";
        Map<String, Object> config = Map.of("cidrBlock", "10.0.0.0/16");
        DesiredResourceState desired =
                new DesiredResourceState(otherKind, "network.main", config, List.of(), Set.of());
        CurrentResourceState current = current("network.main", config, List.of(), "vpc-1");

        ResourceChangeSet result =
                comparator.compare(
                        new DesiredResources(List.of(desired)),
                        new CurrentResources(List.of(current)));

        assertThat(result.diffs()).isEmpty();
    }

    private static DesiredResourceState desired(
            String logicalId, Map<String, Object> config, List<String> deps) {
        return new DesiredResourceState(TEST_KIND, logicalId, config, deps, Set.of());
    }

    private static CurrentResourceState current(
            String logicalId, Map<String, Object> config, List<String> deps, String physicalId) {
        return new CurrentResourceState(TEST_KIND, logicalId, config, deps, Set.of(), physicalId);
    }
}
