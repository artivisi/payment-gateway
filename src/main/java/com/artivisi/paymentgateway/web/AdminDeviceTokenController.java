package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.service.DeviceAuthService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.security.Principal;

/**
 * The device tokens in force, and the way to end one.
 *
 * <p>A token is a thirty-day credential carrying its operator's permissions. Until this page
 * existed, one that leaked could only be stopped by disabling the operator or editing the database.
 */
@Controller
@RequestMapping("/admin/device-tokens")
public class AdminDeviceTokenController {

    private final DeviceAuthService deviceAuthService;

    public AdminDeviceTokenController(DeviceAuthService deviceAuthService) {
        this.deviceAuthService = deviceAuthService;
    }

    @GetMapping
    public String list(Model model) {
        model.addAttribute("tokens", deviceAuthService.listActive());
        return "admin/device-token/list";
    }

    @PostMapping("/{id}/revoke")
    public String revoke(@PathVariable String id, Principal principal, RedirectAttributes ra) {
        try {
            deviceAuthService.revoke(id, principal.getName());
            ra.addFlashAttribute("message", "Device token revoked.");
        } catch (RuntimeException e) {
            ra.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/device-tokens";
    }
}
