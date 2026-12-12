package top.egon.cola.component.common.mybatis.datascope;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusInnerInterceptorAutoConfiguration;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.annotation.MapperScan;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import top.egon.cola.component.common.id.snowflake.SnowflakeIdGenerator;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusAutoConfiguration;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.common.mybatis.routing.EgonColaPhysicalTargetBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRouteResult;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaWriteTargetResolver;
import top.egon.cola.component.common.mybatis.support.TestBusinessMapper;
import top.egon.cola.component.common.mybatis.support.TestBusinessModel;
import top.egon.cola.component.common.mybatis.support.TestBusinessRepository;
import top.egon.cola.component.common.mybatis.support.TestTenantIdProvider;
import top.egon.cola.component.common.mybatis.support.TestUserIdProvider;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies unified single-base-class {@code EgonModel} DataScope behavior across {@code SELECT},
 * {@code INSERT}, {@code UPDATE}, and versioned soft {@code DELETE}.
 */
class EgonColaDataScopeIntegrationTest {

    private static final ValidatorFactory VALIDATORS = Validation.buildDefaultValidatorFactory();
    private static Path extraMapperXml;

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    ValidationAutoConfiguration.class,
                    EgonColaMybatisPlusAutoConfiguration.class,
                    MybatisPlusInnerInterceptorAutoConfiguration.class,
                    MybatisPlusAutoConfiguration.class))
            .withUserConfiguration(H2DataScopeConfiguration.class)
            .withBean(TestTenantIdProvider.class, TestTenantIdProvider::new)
            .withBean(TestUserIdProvider.class, TestUserIdProvider::new)
            .withBean(Validator.class, VALIDATORS::getValidator)
            .withBean(Clock.class, () -> Clock.fixed(
                    Instant.parse("2026-12-12T00:00:00Z"), ZoneOffset.UTC));

    @BeforeAll
    static void initSnowflakeAndMapper() throws IOException {
        SnowflakeIdGenerator.initialize(0L, Duration.ofMillis(5));
        extraMapperXml = Files.createTempFile("egon-cola-datascope-", ".xml");
        Files.writeString(extraMapperXml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="%s">
                  <update id="attemptOrgMutation">
                    UPDATE test_business_record
                    SET org_id = #{orgId}, version = version + 1,
                        update_user_id = #{updateUserId}, update_time = #{updateTime}
                    WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL AND version = #{version}
                  </update>
                  <update id="attemptDeptMutation">
                    UPDATE test_business_record
                    SET dept_id = #{deptId}, version = version + 1,
                        update_user_id = #{updateUserId}, update_time = #{updateTime}
                    WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL AND version = #{version}
                  </update>
                </mapper>
                """.formatted(TestBusinessMapper.class.getName()));
    }

    @AfterEach
    void clearThreadState() {
        EgonColaDataScopeContext.clear();
        MDC.clear();
    }

    @AfterAll
    static void cleanup() throws IOException {
        VALIDATORS.close();
        if (extraMapperXml != null) {
            Files.deleteIfExists(extraMapperXml);
        }
    }

    @Test
    void filtersQueriesAcrossAllOrgRegionDeptCustomSelfAndDenyDimensions() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            var tenant = context.getBean(TestTenantIdProvider.class);
            var user = context.getBean(TestUserIdProvider.class);
            var repo = context.getBean(TestBusinessRepository.class);

            tenant.set(41L);

            // Seed rows across different orgs, depts, and users (including orgs mapped from region).
            user.set("user-alpha");
            TestBusinessModel rowOrg100Dept10 = insertWithActor(repo, 100L, 10L, "hq-rd");
            TestBusinessModel rowOrg101Dept11 = insertWithActor(repo, 101L, 11L, "sub-org-sales");

            user.set("user-beta");
            TestBusinessModel rowOrg200Dept20 = insertWithActor(repo, 200L, 20L, "east-region-branch");

            user.set("user'quote");
            TestBusinessModel rowOrg300SelfSpecial = insertWithActor(repo, 300L, 30L, "quoted-owner-row");

            // 1. ALL -> sees all 4 rows in tenant 41
            try (var ignored = EgonColaDataScopeContext.open(100L, 10L, EgonColaCompiledDataScope.all())) {
                assertThat(repo.list()).extracting(TestBusinessModel::getId)
                        .containsExactlyInAnyOrder(
                                rowOrg100Dept10.getId(),
                                rowOrg101Dept11.getId(),
                                rowOrg200Dept20.getId(),
                                rowOrg300SelfSpecial.getId());
            }

            // 2. ORG_AND_SUB / REGION -> resolved org_id set {100, 101}
            try (var ignored = EgonColaDataScopeContext.open(100L, 10L,
                    EgonColaCompiledDataScope.ofOrgIds(List.of(100L, 101L)))) {
                assertThat(repo.list()).extracting(TestBusinessModel::getId)
                        .containsExactlyInAnyOrder(rowOrg100Dept10.getId(), rowOrg101Dept11.getId());
                assertThat(repo.getById(rowOrg200Dept20.getId())).isNull();
            }

            // 3. DEPT -> dept_id = 20
            try (var ignored = EgonColaDataScopeContext.open(200L, 20L,
                    EgonColaCompiledDataScope.ofDeptIds(List.of(20L)))) {
                assertThat(repo.list()).extracting(TestBusinessModel::getId)
                        .containsExactly(rowOrg200Dept20.getId());
            }

            // 4. SELF -> create_user_id = userId (including OR precedence safety on business wrapper)
            try (var ignored = EgonColaDataScopeContext.open(300L, 30L,
                    EgonColaCompiledDataScope.ofSelf("user'quote"))) {
                List<TestBusinessModel> rows = repo.list(Wrappers.<TestBusinessModel>lambdaQuery()
                        .eq(TestBusinessModel::getTitle, "hq-rd")
                        .or()
                        .eq(TestBusinessModel::getTitle, "quoted-owner-row"));
                assertThat(rows).extracting(TestBusinessModel::getId)
                        .containsExactly(rowOrg300SelfSpecial.getId());
            }

            // 5. CUSTOM + RBAC3 multi-role union (dept 10 U org 200)
            EgonColaCompiledDataScope unionScope = EgonColaCompiledDataScope.union(List.of(
                    EgonColaCompiledDataScope.ofDeptIds(List.of(10L)),
                    EgonColaCompiledDataScope.ofOrgIds(List.of(200L))));
            try (var ignored = EgonColaDataScopeContext.open(100L, 10L, unionScope)) {
                assertThat(repo.list()).extracting(TestBusinessModel::getId)
                        .containsExactlyInAnyOrder(rowOrg100Dept10.getId(), rowOrg200Dept20.getId());
            }

            // 6. DENY -> sees 0 rows
            try (var ignored = EgonColaDataScopeContext.open(100L, 10L, EgonColaCompiledDataScope.deny())) {
                assertThat(repo.list()).isEmpty();
                assertThat(repo.count()).isZero();
            }
        });
    }

    @Test
    void enforcesWriteScopeOnInsertUpdateDeleteAndPreservesHistoricalOrgDeptSnapshot() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            var tenant = context.getBean(TestTenantIdProvider.class);
            var user = context.getBean(TestUserIdProvider.class);
            var repo = context.getBean(TestBusinessRepository.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var sql = context.getBean(SqlSessionTemplate.class);

            tenant.set(41L);
            user.set("staff-user-1");

            // Insert auto-fills org_id & dept_id from MDC when context snapshot is absent
            MDC.put("orgId", "100");
            MDC.put("deptId", "10");
            TestBusinessModel org100Row = new TestBusinessModel().businessValues("initial-100", "v1");
            assertThat(repo.save(org100Row)).isTrue();
            assertThat(org100Row.getOrgId()).isEqualTo(100L);
            assertThat(org100Row.getDeptId()).isEqualTo(10L);

            MDC.put("orgId", "200");
            MDC.put("deptId", "20");
            TestBusinessModel org200Row = new TestBusinessModel().businessValues("initial-200", "v1");
            assertThat(repo.save(org200Row)).isTrue();

            // Upstream actor org/dept changes to (999, 99); updating existing row MUST NOT change persisted org_id/dept_id
            MDC.put("orgId", "999");
            MDC.put("deptId", "99");
            TestBusinessModel updateAttempt = new TestBusinessModel()
                    .businessValues("updated-100", "v2");
            updateAttempt.setId(org100Row.getId());
            updateAttempt.setVersion(org100Row.getVersion());
            updateAttempt.setOrgId(999L);
            updateAttempt.setDeptId(99L);
            assertThat(repo.updateById(updateAttempt)).isTrue();

            Map<String, Object> persisted = jdbc.queryForMap(
                    "SELECT org_id, dept_id, title FROM test_business_record WHERE id = ?",
                    org100Row.getId());
            assertThat(((Number) persisted.get("ORG_ID")).longValue()).isEqualTo(100L);
            assertThat(((Number) persisted.get("DEPT_ID")).longValue()).isEqualTo(10L);
            assertThat(persisted.get("TITLE")).isEqualTo("updated-100");

            // Explicit SQL mutation of org_id or dept_id is strictly forbidden
            assertThatThrownBy(() -> sql.update(
                    TestBusinessMapper.class.getName() + ".attemptOrgMutation",
                    Map.of("id", org100Row.getId(), "tenantId", 41L, "orgId", 999L,
                            "version", 1L, "updateUserId", "staff-user-1",
                            "updateTime", Instant.parse("2026-12-12T00:00:00Z"))))
                    .hasRootCauseMessage("TECHNICAL_COLUMN_MUTATION_FORBIDDEN");
            assertThatThrownBy(() -> sql.update(
                    TestBusinessMapper.class.getName() + ".attemptDeptMutation",
                    Map.of("id", org100Row.getId(), "tenantId", 41L, "deptId", 99L,
                            "version", 1L, "updateUserId", "staff-user-1",
                            "updateTime", Instant.parse("2026-12-12T00:00:00Z"))))
                    .hasRootCauseMessage("TECHNICAL_COLUMN_MUTATION_FORBIDDEN");

            // ActionScope <= QueryScope: can query org {100, 200}, but can only edit/delete dept {10}
            try (var ignored = EgonColaDataScopeContext.open(
                    100L,
                    10L,
                    EgonColaCompiledDataScope.ofOrgIds(List.of(100L, 200L)),
                    EgonColaCompiledDataScope.ofDeptIds(List.of(10L)))) {

                // Both rows are readable
                assertThat(repo.list()).hasSize(2);

                // Out-of-scope INSERT (org 200, dept 20) is rejected before hitting DB
                TestBusinessModel forbiddenInsert = new TestBusinessModel().businessValues("bad", "bad");
                forbiddenInsert.setOrgId(200L);
                forbiddenInsert.setDeptId(20L);
                assertThatThrownBy(() -> repo.save(forbiddenInsert))
                        .hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasRootCauseMessage("DATA_SCOPE_WRITE_FORBIDDEN");

                // Out-of-action-scope UPDATE on org200Row (dept 20) affects 0 rows -> false
                TestBusinessModel forbiddenUpdate = new TestBusinessModel().businessValues("hacked-200", "v2");
                forbiddenUpdate.setId(org200Row.getId());
                forbiddenUpdate.setVersion(org200Row.getVersion());
                assertThat(repo.updateById(forbiddenUpdate)).isFalse();
                assertThat(repo.getById(org200Row.getId()).getTitle()).isEqualTo("initial-200");

                // Out-of-action-scope DELETE on org200Row affects 0 rows -> false
                assertThat(repo.removeById(org200Row.getId())).isFalse();
                assertThat(repo.getById(org200Row.getId())).isNotNull();

                // In-scope DELETE on org100Row (org 100, dept 10) succeeds
                assertThat(repo.removeById(org100Row.getId())).isTrue();
                assertThat(repo.getById(org100Row.getId())).isNull();
            }
        });
    }

    @Test
    void supportsRequireContextFailClosedAndUnscopedEscapeHatch() {
        contextRunner.withPropertyValues(
                        EgonColaMybatisPlusProperties.PREFIX + ".data-scope.require-context=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    context.getBean(TestTenantIdProvider.class).set(41L);
                    context.getBean(TestUserIdProvider.class).set("strict-operator");
                    var repo = context.getBean(TestBusinessRepository.class);

                    assertThatThrownBy(repo::list)
                            .hasRootCauseMessage("DATA_SCOPE_CONTEXT_MISSING");

                    TestBusinessModel created = EgonColaDataScopeContext.executeUnscoped(() -> {
                        TestBusinessModel row = new TestBusinessModel().businessValues("system-seed", "ok");
                        assertThat(repo.save(row)).isTrue();
                        return row;
                    });

                    try (var ignored = EgonColaDataScopeContext.open(0L, 0L, EgonColaCompiledDataScope.deny())) {
                        assertThat(repo.getById(created.getId())).isNull();
                        TestBusinessModel unscopedFound = EgonColaDataScopeContext.executeUnscoped(
                                () -> repo.getById(created.getId()));
                        assertThat(unscopedFound).isNotNull();
                    }
                });
    }

    private static TestBusinessModel insertWithActor(TestBusinessRepository repo,
                                                     long orgId,
                                                     long deptId,
                                                     String title) {
        try (var ignored = EgonColaDataScopeContext.open(orgId, deptId, EgonColaCompiledDataScope.all())) {
            TestBusinessModel row = new TestBusinessModel().businessValues(title, "payload-" + title);
            assertThat(repo.save(row)).isTrue();
            assertThat(row.getOrgId()).isEqualTo(orgId);
            assertThat(row.getDeptId()).isEqualTo(deptId);
            return row;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @MapperScan(basePackageClasses = TestBusinessMapper.class)
    static class H2DataScopeConfiguration {

        @Bean
        DataSource dataSource() {
            JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:datascope_" + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
            source.setUser("sa");
            source.setPassword("");
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
            return source;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        SqlSessionTemplate sqlSessionTemplate(SqlSessionFactory factory) {
            return new SqlSessionTemplate(factory);
        }

        @Bean("dataScopeMapperXmlCustomizer")
        com.baomidou.mybatisplus.autoconfigure.MybatisPlusPropertiesCustomizer mapperXmlCustomizer() {
            return properties -> properties.setMapperLocations(new String[]{
                    "classpath*:mybatis/*.xml", extraMapperXml.toUri().toString()});
        }

        @Bean
        TestBusinessRepository testBusinessRepository(TestBusinessMapper mapper,
                                                      EgonColaMybatisPlusProperties properties) {
            return new TestBusinessRepository(mapper, properties);
        }

        @Bean("egonColaRoutingProfiles")
        Map<String, EgonColaRoutingProfileBO> routingProfiles() {
            return Map.of();
        }

        @Bean("egonColaWriteTargetResolver")
        EgonColaWriteTargetResolver writeTargetResolver() {
            return query -> new EgonColaRouteResult(
                    List.of(new EgonColaPhysicalTargetBO("h2_primary", "public", query.logicalTable())),
                    "a".repeat(64));
        }
    }
}
