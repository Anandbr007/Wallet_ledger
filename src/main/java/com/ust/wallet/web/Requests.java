package com.ust.wallet.web;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Request bodies. JSON uses snake_case (global Jackson setting). Unknown properties, "100" for a number and 10.5 for an
 * integer are all rejected with 400 (see application.yml). Amounts are integer paise.
 */
public final class Requests {
    private Requests() {}

    public record UserRequest(
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Size(max = 254) @Pattern(regexp = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$") String email,
            @NotBlank @Pattern(regexp = "^\\+?[0-9]{8,15}$") String phone,
            @Pattern(regexp = "PENDING|VERIFIED|REJECTED") String kycStatus) {}

    public record WalletRequest(@NotBlank @Size(max = 40) String label) {}

    /** Body of POST /transfers/topup and POST /transfers/withdraw. */
    public record WalletAmountRequest(
            @NotNull Long walletId,
            @NotNull @Positive @Max(1_000_000_000_000L) Long amount,
            @Size(max = 280) String note) {}

    public record TransferRequest(
            @NotNull Long fromWalletId,
            @NotNull Long toWalletId,
            @NotNull @Positive @Max(1_000_000_000_000L) Long amount,
            @Size(max = 280) String note) {}

    public record AskRequest(@NotBlank @Size(max = 500) String question) {}

    public record ReverseRequest(@Size(max = 280) String note) {}

    /** Body of POST /admin/risk/{transfer_id}/decision. "reverse" on a held transfer cancels it before any money moved. */
    public record DecisionRequest(@NotNull @Pattern(regexp = "release|reverse") String decision) {}
}
