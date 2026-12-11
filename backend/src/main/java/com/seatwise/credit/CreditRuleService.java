package com.seatwise.credit;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 信用规则应用入口：按调用方提供的政策覆盖值解析，不重新读取生效版本。 */
@Service
public class CreditRuleService {

    public List<CreditRule> resolve(Map<String, Integer> deltas) {
        return CreditRules.resolve(deltas);
    }
}
