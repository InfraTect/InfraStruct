package com.infrastruct.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * {@link Validator} 의 경계 조건과 현재 동작을 고정하는 추가 테스트.
 *
 * <p>{@code [현재 동작]} 이 붙은 테스트는 "맞다"고 판단한 동작이 아니라 <b>지금 코드가 실제로 하는 일</b>을 기록한 것이다. 대부분 spec 의 "보류된
 * 행동"에 해당한다. 해당 규칙을 구현하면 이 테스트를 뒤집는다.
 */
class ValidatorEdgeCaseTest {

    private static final Kind TEST_KIND = () -> "test-kind";

    /** 공통 검증만 하는 가장 단순한 검증기. */
    private final Validator validator = new Validator() {};

    @Nested
    @DisplayName("입력 형태")
    class InputShape {

        @Test
        @DisplayName("빈 DesiredResources 는 유효하다")
        void emptyResourcesAreValid() {
            ValidationResult result = validator.validate(new DesiredResources(List.of()));

            assertThat(result.isValid()).isTrue();
        }

        @Test
        @DisplayName("같은 입력으로 두 번 호출해도 같은 결과다 (무상태)")
        void repeatedCallsReturnSameResult() {
            DesiredResources input =
                    new DesiredResources(
                            List.of(resource("a", List.of("a")), resource(" ", List.of())));

            assertThat(validator.validate(input)).isEqualTo(validator.validate(input));
        }

        @Test
        @DisplayName("공백 logicalId 자원이 여럿이어도 중복으로 세지 않는다")
        void blankLogicalIdsAreNotReportedAsDuplicates() {
            ValidationResult result =
                    validator.validate(
                            new DesiredResources(
                                    List.of(resource(" ", List.of()), resource(" ", List.of()))));

            assertThat(codes(result)).containsExactly("MISSING_LOGICAL_ID", "MISSING_LOGICAL_ID");
        }

        @Test
        @DisplayName("같은 logicalId 가 세 번 나오면 중복 위반은 두 개다")
        void tripleDuplicateProducesTwoViolations() {
            ValidationResult result =
                    validator.validate(
                            new DesiredResources(
                                    List.of(
                                            resource("dup", List.of()),
                                            resource("dup", List.of()),
                                            resource("dup", List.of()))));

            assertThat(codes(result))
                    .containsExactly("DUPLICATE_LOGICAL_ID", "DUPLICATE_LOGICAL_ID");
        }

        @Test
        @DisplayName("빈 문자열과 공백 필수 필드 이름은 각각 위반이다")
        void emptyAndBlankRequiredFieldNamesAreBothReported() {
            DesiredResourceState resource =
                    new DesiredResourceState(
                            TEST_KIND, "vpc", Map.of(), List.of(), Set.of("", "  "));

            ValidationResult result = validator.validate(new DesiredResources(List.of(resource)));

            assertThat(codes(result))
                    .containsExactly("INVALID_REQUIRED_FIELD_NAME", "INVALID_REQUIRED_FIELD_NAME");
        }
    }

    @Nested
    @DisplayName("순환 의존 검출")
    class Cycles {

        @Test
        @DisplayName("서로 독립인 순환 두 개는 위반 두 개다")
        void twoIndependentCyclesProduceTwoViolations() {
            ValidationResult result =
                    validate(
                            resource("a", List.of("b")),
                            resource("b", List.of("a")),
                            resource("x", List.of("y")),
                            resource("y", List.of("x")));

            assertThat(codes(result)).containsExactly("CYCLIC_DEPENDENCY", "CYCLIC_DEPENDENCY");
        }

        @Test
        @DisplayName("한 정점을 공유하는 순환 두 개(a⇄b, b⇄c)도 각각 보고된다")
        void overlappingCyclesAreBothReported() {
            ValidationResult result =
                    validate(
                            resource("a", List.of("b")),
                            resource("b", List.of("a", "c")),
                            resource("c", List.of("b")));

            assertThat(messages(result))
                    .containsExactly(
                            "순환 dependency가 발견되었습니다: a -> b -> a",
                            "순환 dependency가 발견되었습니다: b -> c -> b");
        }

        @Test
        @DisplayName("순환 밖에서 진입해도 메시지에는 순환 구간만 나온다")
        void cyclePathExcludesEntryPrefix() {
            ValidationResult result =
                    validate(
                            resource("entry", List.of("a")),
                            resource("a", List.of("b")),
                            resource("b", List.of("a")));

            assertThat(messages(result)).containsExactly("순환 dependency가 발견되었습니다: a -> b -> a");
            assertThat(result.violations().get(0).logicalId()).isEqualTo("a");
        }

        @Test
        @DisplayName("여러 진입점이 같은 순환을 가리켜도 한 번만 보고된다")
        void sameCycleReachedTwiceIsReportedOnce() {
            ValidationResult result =
                    validate(
                            resource("a", List.of("b")),
                            resource("b", List.of("a")),
                            resource("c", List.of("a")),
                            resource("d", List.of("b")));

            assertThat(codes(result)).containsExactly("CYCLIC_DEPENDENCY");
        }

        @Test
        @DisplayName("같은 의존이 목록에 두 번 있어도 순환으로 오판하지 않는다")
        void duplicatedDependencyEntryIsNotACycle() {
            ValidationResult result =
                    validate(resource("subnet", List.of("vpc", "vpc")), resource("vpc", List.of()));

            assertThat(result.isValid()).isTrue();
        }

        @Test
        @DisplayName("긴 의존 사슬(2,000개)에서도 StackOverflow 없이 통과한다")
        void longChainDoesNotOverflowStack() {
            List<DesiredResourceState> chain = new ArrayList<>();
            for (int i = 0; i < 2_000; i++) {
                chain.add(resource("r" + i, i == 0 ? List.of() : List.of("r" + (i - 1))));
            }

            assertThat(validator.validate(new DesiredResources(chain)).isValid()).isTrue();
        }

        @Test
        @DisplayName("[현재 동작] 중복 logicalId 의 두 번째 자원을 거치는 순환은 놓친다")
        void cycleThroughSecondDuplicateIsMissed() {
            ValidationResult result =
                    validate(
                            resource("a", List.of()),
                            resource("a", List.of("b")),
                            resource("b", List.of("a")));

            assertThat(codes(result)).containsExactly("DUPLICATE_LOGICAL_ID");
        }
    }

    @Nested
    @DisplayName("아직 검사하지 않는 규칙 (spec 보류 항목)")
    class NotYetValidated {

        @Test
        @DisplayName("[현재 동작] @Required 필드에 값이 없어도 통과한다")
        void missingRequiredValueIsNotReported() {
            DesiredResourceState vpc =
                    new DesiredResourceState(TEST_KIND, "vpc", Map.of(), List.of(), Set.of("cidr"));

            assertThat(validator.validate(new DesiredResources(List.of(vpc))).isValid()).isTrue();
        }

        @Test
        @DisplayName("[해결 #58] @Required 필드 값이 빈 문자열이면 EMPTY_REQUIRED_VALUE 위반이다")
        void emptyRequiredValueIsReported() {
            DesiredResourceState vpc =
                    new DesiredResourceState(
                            TEST_KIND, "vpc", Map.of("cidr", ""), List.of(), Set.of("cidr"));

            ValidationResult result = validator.validate(new DesiredResources(List.of(vpc)));

            assertThat(codes(result)).containsExactly("EMPTY_REQUIRED_VALUE");
        }

        @Test
        @DisplayName("[현재 동작] 존재하지 않는 자원을 의존해도 통과한다")
        void danglingDependencyIsNotReported() {
            ValidationResult result = validate(resource("server", List.of("ghost-subnet")));

            assertThat(result.isValid()).isTrue();
        }
    }

    @Nested
    @DisplayName("프로바이더 검증과의 결합")
    class ProviderHook {

        @Test
        @DisplayName("위반 순서는 공통 검증 → 프로바이더 검증이다")
        void commonViolationsComeBeforeProviderViolations() {
            Violation providerViolation = new Violation("NCP_BAD_CIDR", "vpc", "cidr", "잘못된 CIDR");
            Validator withProvider =
                    new Validator() {
                        @Override
                        protected ValidationResult validateProviderResource(DesiredResources r) {
                            return new ValidationResult(List.of(providerViolation));
                        }
                    };

            ValidationResult result =
                    withProvider.validate(new DesiredResources(List.of(resource(" ", List.of()))));

            assertThat(codes(result)).containsExactly("MISSING_LOGICAL_ID", "NCP_BAD_CIDR");
        }

        @Test
        @DisplayName("프로바이더가 null 을 돌려주면 원인을 밝힌 NPE 가 난다")
        void nullProviderResultIsRejected() {
            Validator broken =
                    new Validator() {
                        @Override
                        protected ValidationResult validateProviderResource(DesiredResources r) {
                            return null;
                        }
                    };

            assertThatNullPointerException()
                    .isThrownBy(() -> broken.validate(new DesiredResources(List.of())))
                    .withMessageContaining("validateProviderResource");
        }

        @Test
        @DisplayName("[현재 동작] 프로바이더 검증의 예외는 감싸지 않고 그대로 올라온다")
        void providerExceptionPropagatesUnwrapped() {
            Validator throwing =
                    new Validator() {
                        @Override
                        protected ValidationResult validateProviderResource(DesiredResources r) {
                            throw new IllegalStateException("NCP API 호출 실패");
                        }
                    };

            assertThatIllegalStateException()
                    .isThrownBy(() -> throwing.validate(new DesiredResources(List.of())))
                    .withMessage("NCP API 호출 실패");
        }
    }

    private ValidationResult validate(DesiredResourceState... resources) {
        return validator.validate(new DesiredResources(List.of(resources)));
    }

    private static List<String> codes(ValidationResult result) {
        return result.violations().stream().map(Violation::code).toList();
    }

    private static List<String> messages(ValidationResult result) {
        return result.violations().stream().map(Violation::message).toList();
    }

    private static DesiredResourceState resource(String logicalId, List<String> dependencies) {
        return new DesiredResourceState(TEST_KIND, logicalId, Map.of(), dependencies, Set.of());
    }
}
