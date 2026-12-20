package com.emall.product.service;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.product.api.ProductExceptionHandler;
import com.emall.product.api.ProductQuoteController;
import com.emall.product.domain.ProductStatus;
import com.emall.product.repository.InMemoryOutboxRepository;
import com.emall.product.repository.InMemoryProductRepository;
import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

class ProductQuoteHttpIT {
    @ParameterizedTest
    @ValueSource(strings = {"trade-core", "production"})
    void bothProfilesServeOnlyCurrentOnSaleQuotes(String profile) throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            org.springframework.test.context.support.TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                    "emall.storage=memory");
            context.getEnvironment().setActiveProfiles(profile);
            context.register(Config.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var products = context.getBean(ProductService.class);
            long id = products.create(1, "keyboard", "office", new BigDecimal("12.34")).skuId();
            String path = "/api/products/" + id + "/quote";
            mvc.perform(get(path).param("quantity", "2")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("CONFLICT"));
            products.changeStatus(id, ProductStatus.ON_SALE);
            mvc.perform(get(path).param("quantity", "2")).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.subtotal").value(24.68));
            products.changePrice(id, new BigDecimal("15.00"));
            mvc.perform(get(path).param("quantity", "2")).andExpect(jsonPath("$.data.subtotal").value(30.0));
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({ProductQuoteController.class, ProductExceptionHandler.class})
    static class Config {
        @Bean
        ProductService productService() {
            return new ProductService(new InMemoryProductRepository(), new InMemoryOutboxRepository(),
                    new SnowflakeIdGenerator(1));
        }
    }
}
