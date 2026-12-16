package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sanhua.marketingcost.entity.system.SysOperationLog;
import com.sanhua.marketingcost.mapper.SysOperationLogMapper;
import com.sanhua.marketingcost.service.BusinessTimeHistory;
import com.sanhua.marketingcost.service.SysOperationLogService;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.ZoneOffset;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 操作日志查询 Service 实现（T30）
 */
@Service
public class SysOperationLogServiceImpl implements SysOperationLogService {
    @Autowired(required = false)
    private BusinessTimeHistory businessTimes = BusinessTimeHistory.NONE;

    private final SysOperationLogMapper operationLogMapper;

    public SysOperationLogServiceImpl(SysOperationLogMapper operationLogMapper) {
        this.operationLogMapper = operationLogMapper;
    }

    @Override
    public IPage<SysOperationLog> listLogs(int pageNum, int pageSize,
                                           String operName, String title,
                                           Integer businessType, Integer status,
                                           String businessUnitType,
                                           LocalDateTime beginTime, LocalDateTime endTime) {
        LambdaQueryWrapper<SysOperationLog> wrapper = Wrappers.lambdaQuery(SysOperationLog.class);
        // 操作人 / 模块标题支持模糊匹配，其余精确匹配
        if (StringUtils.hasText(operName)) {
            wrapper.like(SysOperationLog::getOperName, operName);
        }
        if (StringUtils.hasText(title)) {
            wrapper.like(SysOperationLog::getTitle, title);
        }
        if (businessType != null) {
            wrapper.eq(SysOperationLog::getBusinessType, businessType);
        }
        if (status != null) {
            wrapper.eq(SysOperationLog::getStatus, status);
        }
        if (StringUtils.hasText(businessUnitType)) {
            wrapper.eq(SysOperationLog::getBusinessUnitType, businessUnitType);
        }
        // 先按同一口径过滤，再分页。切换后所有新行的本地时间都晚于历史 UTC 行。
        LocalDateTime cutoff = businessTimes.utcBefore();
        if (cutoff == null) {
            wrapper.ge(beginTime != null, SysOperationLog::getOperTime, beginTime);
            wrapper.le(endTime != null, SysOperationLog::getOperTime, endTime);
        } else if (beginTime != null || endTime != null) {
            wrapper.and(range -> range
                .nested(old -> old.lt(SysOperationLog::getOperTime, cutoff)
                    .ge(beginTime != null, SysOperationLog::getOperTime, asUtc(beginTime))
                    .le(endTime != null, SysOperationLog::getOperTime, asUtc(endTime)))
                .or(current -> current.ge(SysOperationLog::getOperTime, cutoff)
                    .ge(beginTime != null, SysOperationLog::getOperTime, beginTime)
                    .le(endTime != null, SysOperationLog::getOperTime, endTime)));
        }
        wrapper.orderByDesc(SysOperationLog::getOperTime).orderByDesc(SysOperationLog::getOperId);
        IPage<SysOperationLog> page = operationLogMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        return page.convert(this::forDisplay);
    }

    @Override
    public SysOperationLog getById(Long operId) {
        return forDisplay(operationLogMapper.selectById(operId));
    }

    private LocalDateTime asUtc(LocalDateTime beijingTime) {
        return beijingTime == null ? null : beijingTime.atZone(CostPricingPeriodUtils.BUSINESS_ZONE)
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private SysOperationLog forDisplay(SysOperationLog row) {
        if (row == null || businessTimes.utcBefore() == null) return row;
        SysOperationLog copy = new SysOperationLog();
        BeanUtils.copyProperties(row, copy);
        copy.setOperTime(businessTimes.fromOldJvm(row.getOperTime()));
        copy.setCreatedAt(businessTimes.fromOldJvm(row.getCreatedAt()));
        copy.setUpdatedAt(businessTimes.fromOldJvm(row.getUpdatedAt()));
        return copy;
    }

    @Override
    @Transactional
    public int deleteByIds(List<Long> operIds) {
        if (operIds == null || operIds.isEmpty()) {
            return 0;
        }
        // deleteByIds 会应用 @TableLogic，deleted=1
        return operationLogMapper.deleteByIds(operIds);
    }

    @Override
    @Transactional
    public int cleanAll() {
        // 逻辑清空：对所有未删除记录置 deleted=1；走 MP 自动 WHERE deleted=0
        return operationLogMapper.delete(Wrappers.lambdaQuery(SysOperationLog.class));
    }
}
