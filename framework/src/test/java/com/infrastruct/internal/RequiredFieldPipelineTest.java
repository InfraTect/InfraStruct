package com.infrastruct.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.infrastruct.spi.DesiredResourceState;
import com.infrastruct.spi.DesiredResources;
import com.infrastruct.spi.ValidationResult;
import com.infrastruct.spi.Validator;
import com.infrastruct.spi.Violation;
import org.junit.jupiter.api.Test;

/**
 * 실제 {@code @Required} 필드를 가진 자원 클래스를 Scanner → DesiredStateCreator → Validator 로 통과시켜, 필수 필드 값 검사가
 * 앞 단계가 만든 상태와 맞물리는지 본다.
 */
class RequiredFieldPipelineTest {

    private static final String GOOD = "com.infrastruct.fixture.scan.good";
    private static final String EMPTY_REQUIRED = "com.infrastruct.fixture.required";

    private final Validator validator = new Validator() {};

    @Test
    void requiredReferenceFieldIsNotReportedAsEmpty() {
        DesiredResources desired = desiredFrom(GOOD);
        DesiredResourceState subnet =
                desired.resources().stream()
                        .filter(resource -> resource.logicalId().equals("betaSubnet"))
                        .findFirst()
                        .orElseThrow();

        // 전제: @Required 참조 필드 vpc 는 config 가 아니라 dependencies 로 간다.
        assertThat(subnet.requiredFields()).contains("vpc", "cidrBlock");
        assertThat(subnet.config()).doesNotContainKey("vpc");
        assertThat(subnet.dependencies()).contains("alphaVpc");

        assertThat(validator.validate(desired).isValid()).isTrue();
    }

    @Test
    void emptyRequiredScalarFieldIsReportedAfterScan() {
        ValidationResult result = validator.validate(desiredFrom(EMPTY_REQUIRED));

        assertThat(result.violations())
                .singleElement()
                .extracting(Violation::code, Violation::logicalId, Violation::field)
                .containsExactly("EMPTY_REQUIRED_VALUE", "emptyCidrVpc", "cidrBlock");
    }

    private static DesiredResources desiredFrom(String basePackage) {
        return new DesiredStateCreator().create(new ResourceScanner(basePackage).scan());
    }
}
