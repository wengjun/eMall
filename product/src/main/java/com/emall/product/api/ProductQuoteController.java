package com.emall.product.api;

import com.emall.common.api.ApiResponse;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.product.service.ProductService;
import jakarta.validation.constraints.Positive;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProductQuoteController {
    private final ProductService products;

    public ProductQuoteController(ProductService products) {
        this.products = products;
    }

    @GetMapping("/api/products/{skuId}/quote")
    public ResponseEntity<ApiResponse<PriceQuoteView>> quote(@PathVariable @Positive long skuId,
            @RequestParam @Positive int quantity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(products.quote(skuId, quantity)));
    }
}
