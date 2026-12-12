package [=domainImplPackage];

import [=domainFqn];
import [=domainQueryFqn];
import [=domainServiceFqn];
import [=poFqn];
import [=repoPackage].[=repoType];
import [=persistenceConverterFqn];
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.component.common.core.pojo.PageSlice;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Service("[=domainServiceBean]")
@Validated
@Slf4j
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class [=domainImplType] implements [=domainServiceType] {

    @Qualifier("[=repoBean]")
    private final [=repoType] repository;

    @Qualifier("[=persistenceConverterBean]")
    private final [=persistenceConverterType] converter;

    @Override
    @Transactional
    public [=domainType] [=createMethod]([=domainType] value) {
        [=poType] po = converter.toSource(value);
[#list resultDefaultFields as field]
        if (po.get[=field.javaName?cap_first]() == null) {
            throw new IllegalArgumentException("CREATE_RESULT_VALUE_REQUIRED: [=field.column]");
        }
[/#list]
        if (!repository.save(po)) {
            throw [=errorMapper].zeroRows("create", po.getId(), po.getVersion());
        }
        log.info("created {} id={}", "[=tableName]", po.getId());
        return converter.toTarget(po);
    }

    @Override
    @Transactional
    public [=domainType] [=updateMethod]([=domainType] value) {
        [=poType] current = repository.getById(value.getId());
        if (current == null) {
            throw [=errorMapper].missing(value.getId());
        }
        if (!Objects.equals(current.getVersion(), value.getVersion())) {
            throw [=errorMapper].zeroRows("update", value.getId(), value.getVersion());
        }
        [=poType] po = converter.toSource(value);
        po.setId(current.getId());
        po.setTenantId(current.getTenantId());
        po.setOrgId(current.getOrgId());
        po.setDeptId(current.getDeptId());
        po.setCreateUserId(current.getCreateUserId());
        po.setCreateTime(current.getCreateTime());
        po.setVersion(value.getVersion());
[#if hasSecondaryRoot]
        po.set[=secondaryRootJavaName?cap_first](current.get[=secondaryRootJavaName?cap_first]());
[/#if]
        if (!repository.[#if hasSecondaryRoot]updateRouted[#else]updateById[/#if](po)) {
            throw [=errorMapper].zeroRows("update", po.getId(), po.getVersion());
        }
        log.info("updated {} id={} version={}", "[=tableName]", po.getId(), po.getVersion());
[#list businessFields as field]
        if (po.get[=field.javaName?cap_first]() != null) {
            current.set[=field.javaName?cap_first](po.get[=field.javaName?cap_first]());
        }
[/#list]
        current.setVersion(po.getVersion());
        return converter.toTarget(current);
    }

    @Override
    @Transactional
    public void [=deleteMethod](Long id, Long expectedVersion) {
[#if hasSecondaryRoot]
        [=poType] po = repository.getById(id);
        if (po == null) {
            throw [=errorMapper].missing(id);
        }
        if (!Objects.equals(po.getVersion(), expectedVersion)) {
            throw [=errorMapper].zeroRows("delete", id, expectedVersion);
        }
[/#if]
[#if !hasSecondaryRoot]
        [=poType] po = new [=poType]();
        po.setId(id);
        po.setVersion(expectedVersion);
[/#if]
        if (!repository.removeById(po)) {
            throw [=errorMapper].zeroRows("delete", id, expectedVersion);
        }
        log.info("deleted {} id={} version={}", "[=tableName]", id, expectedVersion);
    }

    @Override
    @Transactional(readOnly = true)
    public [=domainType] [=detailMethod](Long id) {
        [=poType] po = repository.getById(id);
        if (po == null) {
            throw [=errorMapper].missing(id);
        }
        return converter.toTarget(po);
    }

    @Override
    @Transactional(readOnly = true)
    public PageSlice<[=domainType]> [=queryMethod]([=domainQueryType] query) {
        int limit = query.getPage().pageSize();
        List<[=poType]> rows = new ArrayList<>(repository.selectByQuery(query, limit + 1, query.getPage().offset()));
        boolean hasNext = rows.size() > limit;
        if (hasNext) {
            rows = rows.subList(0, limit);
        }
        return PageSlice.of(rows.stream().map(converter::toTarget).toList(), hasNext);
    }
}
