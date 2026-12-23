package com.project.hotspot.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

@Slf4j
@Component
public class TossPaymentClient {

    private static final String CONFIRM_URL         = "/v1/payments/confirm";
    private static final String ORDER_INQUIRY_URL   = "/v1/payments/orders/{orderId}";
    private static final int    CONNECT_TIMEOUT_MS  = 3_000;   // 연결 타임아웃 3초
    private static final int    READ_TIMEOUT_MS     = 10_000;  // 읽기 타임아웃 10초

    private final RestClient restClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TossPaymentClient(@Value("${toss.secret-key}") String secretKey) {
        String credentials = Base64.getEncoder()
                .encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));

        // ✅ 타임아웃 적용: Toss API 미응답 시 스레드 점유 방지
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);

        this.restClient = RestClient.builder()
                .baseUrl("https://api.tosspayments.com")
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + credentials)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    /**
     * 토스페이먼츠 결제 최종 승인.
     *
     * Toss가 명확히 거절한 경우(4xx)는 PG에 과금되지 않은 것으로 보고 PaymentException을 던진다.
     * 반면 타임아웃·네트워크 오류·5xx는 "요청이 실제로는 처리됐지만 응답만 못 받았을 가능성"이
     * 있으므로 PaymentUncertainException으로 구분해서 던진다 — 호출자는 이 경우 결제를 실패로
     * 단정하지 말고 PaymentAttemptReconciliationJob의 PG 조회 기반 재확인에 맡겨야 한다.
     */
    public void confirm(String paymentKey, String orderId, BigDecimal amount) {
        try {
            restClient.post()
                    .uri(CONFIRM_URL)
                    .body(Map.of(
                            "paymentKey", paymentKey,
                            "orderId",    orderId,
                            "amount",     amount
                    ))
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException e) {
            log.error("[Toss] 결제 승인 실패 | orderId={} status={} body={}",
                    orderId, e.getStatusCode(), e.getResponseBodyAsString());
            String errorCode = extractErrorCode(e);
            // ALREADY_PROCESSED_PAYMENT: 이 요청 이전에 같은 결제가 이미 승인 처리됐다는 뜻이다.
            // 우리 쪽 앞선 confirm() 시도가 Toss에는 도달했는데 응답만 못 받고 재시도된 경우
            // (예: 주문 생성 전 서버 재시작) 여기 해당할 수 있으므로, 명확한 거절로 단정하지 않고
            // 재확인 배치가 실제 PG 상태를 다시 조회하도록 UNKNOWN으로 넘긴다.
            if (isUncertainStatus(e.getStatusCode()) || isAlreadyProcessed(errorCode)) {
                throw new PaymentUncertainException("결제 승인 응답을 확인할 수 없습니다. 잠시 후 다시 확인해주세요.");
            }
            throw new PaymentException("결제 승인에 실패했습니다. 잠시 후 다시 시도해주세요.");
        } catch (Exception e) {
            log.error("[Toss] 결제 요청 오류 (타임아웃 등) | orderId={}", orderId, e);
            throw new PaymentUncertainException("결제 서버와 통신 중 오류가 발생했습니다. 잠시 후 다시 확인해주세요.");
        }
    }

    /**
     * Toss 주문번호 기준 결제 상태 조회. confirm() 응답을 확신할 수 없을 때
     * PaymentAttemptReconciliationJob이 실제 PG 승인 여부를 다시 물어보는 용도.
     */
    public TossPaymentStatus inquireByOrderId(String orderId) {
        try {
            return restClient.get()
                    .uri(ORDER_INQUIRY_URL, orderId)
                    .retrieve()
                    .body(TossPaymentStatus.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return TossPaymentStatus.notFound(orderId);
            }
            log.error("[Toss] 결제 상태 조회 실패 | orderId={} status={} body={}",
                    orderId, e.getStatusCode(), e.getResponseBodyAsString());
            throw new PaymentException("결제 상태 조회에 실패했습니다.");
        } catch (Exception e) {
            log.error("[Toss] 결제 상태 조회 요청 오류 | orderId={}", orderId, e);
            throw new PaymentException("결제 상태 조회 중 오류가 발생했습니다.");
        }
    }

    private boolean isUncertainStatus(HttpStatusCode status) {
        return status.is5xxServerError();
    }

    /**
     * 토스페이먼츠 결제 취소 (전액 또는 부분).
     * cancelAmount == null 이면 전액 취소.
     * 이미 취소된 결제에 대한 취소 요청(ALREADY_CANCELED_PAYMENT)은 실패가 아니라
     * "목표(과금 취소)가 이미 달성된 상태"이므로 예외를 던지지 않고 조용히 반환한다 —
     * 그렇지 않으면 재확인 배치의 취소 재시도가 이미 취소된 건을 계속 CANCEL_FAILED로 오판한다.
     */
    public void cancel(String paymentKey, String cancelReason, BigDecimal cancelAmount) {
        cancelIdempotent(paymentKey, cancelReason, cancelAmount, null);
    }

    public void cancelIdempotent(String paymentKey, String cancelReason, BigDecimal cancelAmount, String idempotencyKey) {
        Map<String, Object> body = cancelAmount != null
                ? Map.of("cancelReason", cancelReason, "cancelAmount", cancelAmount)
                : Map.of("cancelReason", cancelReason);
        try {
            restClient.post()
                    .uri("/v1/payments/{paymentKey}/cancel", paymentKey)
                    .headers(headers -> { if (idempotencyKey != null) headers.set("Idempotency-Key", idempotencyKey); })
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException e) {
            String errorCode = extractErrorCode(e);
            if (isAlreadyCanceled(errorCode)) {
                log.info("[Toss] 이미 취소된 결제 — 성공으로 간주 | paymentKey={} code={}", paymentKey, errorCode);
                return;
            }
            log.error("[Toss] 결제 취소 실패 | paymentKey={} status={} body={}",
                    paymentKey, e.getStatusCode(), e.getResponseBodyAsString());
            throw new PaymentException("결제 취소에 실패했습니다. 잠시 후 다시 시도해주세요.");
        } catch (Exception e) {
            log.error("[Toss] 결제 취소 요청 오류 | paymentKey={}", paymentKey, e);
            throw new PaymentException("결제 취소 서버와 통신 중 오류가 발생했습니다.");
        }
    }

    /** Toss 오류 응답 본문의 {"code": "...", "message": "..."} 에서 code만 추출. 파싱 실패 시 null. */
    private String extractErrorCode(RestClientResponseException e) {
        try {
            JsonNode node = objectMapper.readTree(e.getResponseBodyAsString());
            JsonNode code = node.get("code");
            return code != null ? code.asText() : null;
        } catch (Exception parseEx) {
            return null;
        }
    }

    private boolean isAlreadyProcessed(String errorCode) {
        return errorCode != null && errorCode.contains("ALREADY_PROCESSED");
    }

    private boolean isAlreadyCanceled(String errorCode) {
        return errorCode != null && errorCode.contains("ALREADY_CANCEL");
    }
}
