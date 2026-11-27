package com.emall.product.api;

import com.emall.common.api.ApiResponse;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.product.service.ProductService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("trade-core")
public class ProductQuoteController {
    private final ProductService products;

    public ProductQuoteController(ProductService products) {
        this.products = products;
    }

    @PostMapping("/api/prices/quotes")
    public ApiResponse<PriceQuoteView> quote(@Valid @RequestBody QuoteRequest request) {
        return ApiResponse.ok(products.quote(request.skuId(), request.quantity()));
    }

    public record QuoteRequest(@Positive long skuId, @Positive int quantity) {
    }
}
