package com.connectone.customer.controller;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.connectone.admin.service.CheckoutCouponService;
import com.connectone.common.config.ConnectOnePrincipal;
import com.connectone.customer.service.CustomerSelfService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Customer self-service: profile edits, primary/disconnected mobile numbers, own refunds, coupon preview. */
@RestController
public class SelfServiceController {

    private final CustomerSelfService selfService;
    private final CheckoutCouponService coupons;

    public SelfServiceController(CustomerSelfService selfService, CheckoutCouponService coupons) {
        this.selfService = selfService;
        this.coupons = coupons;
    }

    @PutMapping("/api/v1/customers/me")
    public ResponseEntity<Void> updateProfile(
            @AuthenticationPrincipal ConnectOnePrincipal principal, @Valid @RequestBody ProfileUpdate request) {
        selfService.updateProfile(principal.userId(), request.firstName(), request.lastName(), request.displayLanguage());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/api/v1/mobile-numbers/{id}/primary")
    public ResponseEntity<Void> makePrimary(@AuthenticationPrincipal ConnectOnePrincipal principal, @PathVariable long id) {
        selfService.makePrimary(principal.userId(), id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/api/v1/mobile-numbers/{id}")
    public ResponseEntity<Void> disconnect(@AuthenticationPrincipal ConnectOnePrincipal principal, @PathVariable long id) {
        selfService.disconnect(principal.userId(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/refunds/me")
    public List<Map<String, Object>> myRefunds(@AuthenticationPrincipal ConnectOnePrincipal principal) {
        return selfService.myRefunds(principal.userId());
    }

    @PostMapping("/api/v1/coupons/validate")
    public CheckoutCouponService.Quote validateCoupon(
            @AuthenticationPrincipal ConnectOnePrincipal principal, @Valid @RequestBody CouponQuoteRequest request) {
        return coupons.quote(selfService.customerId(principal.userId()), request.code().strip(), request.amount());
    }

    public record ProfileUpdate(
            @NotBlank @Size(max = 80) String firstName,
            @NotBlank @Size(max = 80) String lastName,
            @NotBlank @Pattern(regexp = "^[a-z]{2}(-[A-Z]{2})?$") String displayLanguage) {
    }

    public record CouponQuoteRequest(@NotBlank @Size(max = 40) String code, @NotNull @DecimalMin("0.01") BigDecimal amount) {
    }
}
