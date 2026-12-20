package com.lhs.entity.dto;

import com.lhs.common.enums.ResultCode;
import com.lhs.common.exception.ServiceException;
import java.util.List;

/** 空集合表示全部。排序并去重，确保相同选择共用缓存。 */
public record AccessScope(List<Long> domainIds) {
    public static final AccessScope ALL = new AccessScope(List.of());
    public static final AccessScope UNKNOWN = new AccessScope(List.of(0L));

    public AccessScope {
        if (domainIds.stream().anyMatch(id -> id == null || id < 0 || id > 4294967295L)) {
            throw new ServiceException(ResultCode.PARAM_IS_INVALID, "域名 ID 无效");
        }
        domainIds = domainIds.stream().distinct().sorted().toList();
    }
}
