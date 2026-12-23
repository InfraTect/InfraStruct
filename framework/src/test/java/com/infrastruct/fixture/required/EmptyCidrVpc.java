package com.infrastruct.fixture.required;

import com.infrastruct.api.Resource;
import com.infrastruct.fixture.scan.ScanVpc;

/** fixture: {@code @Required cidrBlock} 을 빈 문자열로 둔 자원. Validator 가 빈 값을 잡는지 본다. */
@Resource(name = "emptyCidrVpc")
public class EmptyCidrVpc extends ScanVpc {

    {
        cidrBlock = "";
    }
}
