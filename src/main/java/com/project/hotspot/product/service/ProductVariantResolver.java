package com.project.hotspot.product.service;

import com.project.hotspot.product.domain.Product;
import com.project.hotspot.product.domain.ProductVariant;
import com.project.hotspot.product.repository.ProductVariantRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 결제 준비 단계에서 "이 항목이 재고를 깎을 variant"를 확정한다.
 *
 * <p>variantId가 비면 상품의 유일한 variant로 해석한다. 여러 개면 서버가 무엇을 파는지 추론할 수
 * 없으므로 거절한다. 임의로 고르면 엉뚱한 옵션의 재고가 깎인다.</p>
 */
@Component
@RequiredArgsConstructor
public class ProductVariantResolver {

    private final ProductVariantRepository variantRepository;

    public ProductVariant resolveForPurchase(Product product, Long requestedVariantId) {
        if (requestedVariantId != null) {
            ProductVariant variant = variantRepository.findById(requestedVariantId)
                    .orElseThrow(() -> new EntityNotFoundException("옵션을 찾을 수 없습니다."));
            // 다른 상품의 variantId를 보내면 그 상품의 재고가 깎인다 — 소속을 확인한다.
            if (!variant.getProduct().getId().equals(product.getId()))
                throw new IllegalArgumentException("해당 상품의 옵션이 아닙니다.");
            return variant;
        }

        List<ProductVariant> variants = variantRepository.findByProductId(product.getId());
        if (variants.size() == 1) return variants.get(0);
        if (variants.isEmpty())
            // 조용히 넘기면 재고를 깎지 않고 팔리므로 즉시 막는다.
            throw new IllegalStateException("상품에 재고 옵션이 없습니다. 판매자에게 문의해주세요.");
        throw new IllegalArgumentException("옵션을 선택해주세요.");
    }
}
