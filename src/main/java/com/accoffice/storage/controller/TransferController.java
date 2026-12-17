package com.accoffice.storage.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.storage.TransferService;
import com.accoffice.storage.model.TransferItem;
import com.accoffice.storage.model.TransferRequest;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/admin/storage/transfers")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class TransferController {

    private final TransferService transfers;

    @GetMapping
    public ApiResponse<List<TransferRequest>> list() {
        return ApiResponse.success(transfers.listTransfers());
    }

    @GetMapping("/{id}/items")
    public ApiResponse<List<TransferItem>> items(@PathVariable Long id) {
        return ApiResponse.success(transfers.listItems(id));
    }

    @PostMapping("/preview")
    public ApiResponse<TransferService.TransferPreviewRes> preview(@RequestBody TransferService.TransferPreviewReq req) {
        return ApiResponse.success(transfers.preview(req));
    }

    @PostMapping("/confirm")
    public ApiResponse<TransferService.TransferConfirmRes> confirm(
            @RequestBody TransferService.TransferConfirmReq req,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http) {
        return ApiResponse.success(transfers.confirm(actor.id(), req, http.getRemoteAddr()));
    }
}
