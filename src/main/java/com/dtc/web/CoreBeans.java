package com.dtc.web;

import com.dtc.core.ApprovalsService;
import com.dtc.core.AttachmentsService;
import com.dtc.core.AuthService;
import com.dtc.core.CostingLinesService;
import com.dtc.core.Db;
import com.dtc.core.Env;
import com.dtc.core.Json;
import com.dtc.core.Jwt;
import com.dtc.core.MaterialsService;
import com.dtc.core.PasswordHasher;
import com.dtc.core.PublicDemoService;
import com.dtc.core.RecordsService;
import com.dtc.core.RmPricingService;
import com.dtc.core.SuppliersService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.bcrypt.BCrypt;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Wires the plain-Java services (package com.dtc.core) into Spring. */
@Configuration
public class CoreBeans {

    /** JSON exactly as the Node backend wrote it (see Json). */
    @Bean
    @Primary
    public ObjectMapper objectMapper() {
        return Json.MAPPER;
    }

    @Bean
    public Env env(Environment environment) {
        return environment::getProperty;
    }

    @Bean
    public AppPaths appPaths(Env env) {
        return AppPaths.from(env);
    }

    /** Software versions: upload a package, install it in one click (Admin page > Software Update). */
    @Bean
    public com.dtc.core.UpdateService updateService(Env env) {
        return com.dtc.core.UpdateService.from(env);
    }

    @Bean
    public Db db(DataSource dataSource) {
        return new Db(dataSource);
    }

    /** bcrypt like bcryptjs: UTF-8 bytes, first 72 bytes count, cost 10, $2a$ hashes. */
    @Bean
    public PasswordHasher passwordHasher() {
        return new PasswordHasher() {
            private byte[] bytes(String pw) {
                byte[] b = pw.getBytes(StandardCharsets.UTF_8);
                return b.length > 72 ? Arrays.copyOf(b, 72) : b;
            }

            @Override
            public String hash(String password) {
                return BCrypt.hashpw(bytes(password), BCrypt.gensalt(10));
            }

            @Override
            public boolean matches(String password, String hash) {
                try {
                    return BCrypt.checkpw(bytes(password), hash);
                } catch (IllegalArgumentException e) {
                    return false;
                }
            }
        };
    }

    @Bean
    public Jwt jwt(Env env) {
        return new Jwt(env);
    }

    @Bean
    public AuthService authService(Db db, Env env, Jwt jwt, PasswordHasher hasher) {
        return new AuthService(db, env, jwt, hasher);
    }

    @Bean
    public RecordsService recordsService(Db db) {
        return new RecordsService(db);
    }

    /** Stage M2: submissions through the server. */
    @Bean
    public com.dtc.core.SubmitService submitService(Db db) {
        return new com.dtc.core.SubmitService(db);
    }

    /** Stage M3: "Check Data Changes" on the server. */
    @Bean
    public com.dtc.core.costing.ProductBomService productBomService(Db db) {
        return new com.dtc.core.costing.ProductBomService(db);
    }

    @Bean
    public com.dtc.core.costing.PmService pmService(Db db) {
        return new com.dtc.core.costing.PmService(db);
    }

    @Bean
    public com.dtc.core.costing.ProvisionalScan provisionalScan(Db db) {
        return new com.dtc.core.costing.ProvisionalScan(db);
    }

    /** Stage M1: numbers issued by the server. */
    @Bean
    public com.dtc.core.NumberService numberService(Db db) {
        return new com.dtc.core.NumberService(db);
    }

    @Bean
    public com.dtc.core.WorkflowService workflowService(Db db) {
        return new com.dtc.core.WorkflowService(db);
    }

    @Bean
    public PublicDemoService publicDemoService(Db db, Env env, AuthService auth) {
        return new PublicDemoService(db, env, auth);
    }

    @Bean
    public SuppliersService suppliersService(Db db) {
        return new SuppliersService(db);
    }

    @Bean
    public MaterialsService materialsService(Db db) {
        return new MaterialsService(db);
    }

    @Bean
    public CostingLinesService costingLinesService(Db db) {
        return new CostingLinesService(db);
    }

    @Bean
    public AttachmentsService attachmentsService(Db db, AppPaths paths) {
        return new AttachmentsService(db, paths.attachmentsDir());
    }

    @Bean
    public ApprovalsService approvalsService(Db db) {
        return new ApprovalsService(db);
    }

    @Bean
    public com.dtc.core.costing.CostingService costingService(Db db) {
        return new com.dtc.core.costing.CostingService(db);
    }

    @Bean
    public RmPricingService rmPricingService(Db db) {
        return new RmPricingService(db);
    }
}
