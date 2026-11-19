package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.adapter.spi.BankAdapter;
import com.artivisi.paymentgateway.adapter.spi.SettingSpec;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.dto.EscrowUpdateRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.adapter.spi.BankAdapterRegistry;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import org.springframework.stereotype.Controller;
import java.util.Map;
import java.util.HashMap;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/admin/escrow-accounts")
public class AdminEscrowController {

    private static final String SETTING_PREFIX = "setting.";

    private final EscrowAccountService escrowAccountService;
    private final BankAdapterRegistry adapters;

    public AdminEscrowController(EscrowAccountService escrowAccountService, BankAdapterRegistry adapters) {
        this.adapters = adapters;
        this.escrowAccountService = escrowAccountService;
    }

    @GetMapping
    public String list(Model model) {
        model.addAttribute("escrows", escrowAccountService.list());
        return "admin/escrow/list";
    }

    @GetMapping("/new")
    public String form(Model model) {
        var providers = adapters.adapters().keySet();
        model.addAttribute("providers", providers);
        // The select shows the first provider until the operator picks another; its fields come first.
        settingsModel(model, providers.stream().sorted().findFirst().orElseThrow(
                () -> new IllegalStateException("this build has no bank adapter at all")), Map.of());
        return "admin/escrow/form";
    }

    /** The settings fields of one provider's adapter, swapped into the form when the provider changes. */
    @GetMapping("/settings-fields")
    public String settingsFields(@RequestParam String provider, Model model) {
        settingsModel(model, provider, Map.of());
        return "admin/escrow/settings :: fields";
    }

    private void settingsModel(Model model, String provider, Map<String, String> stored) {
        BankAdapter adapter = adapters.forProvider(provider).orElseThrow(
                () -> new IllegalArgumentException("no adapter for provider '" + provider + "' in this build"));
        Map<String, String> visible = new HashMap<>();
        for (SettingSpec spec : adapter.settings()) {
            if (!spec.secret() && stored.containsKey(spec.key())) {
                visible.put(spec.key(), stored.get(spec.key()));
            }
        }
        model.addAttribute("settingSpecs", adapter.settings());
        model.addAttribute("settingValues", visible);
        model.addAttribute("settingKeysSet", stored.keySet());
    }

    /** Form fields named {@code setting.<key>}, as the adapter settings they carry. */
    private static Map<String, String> submittedSettings(Map<String, String> form) {
        Map<String, String> settings = new HashMap<>();
        form.forEach((name, value) -> {
            if (name.startsWith(SETTING_PREFIX)) {
                settings.put(name.substring(SETTING_PREFIX.length()), value);
            }
        });
        return settings;
    }

    @PostMapping
    public String create(
            @RequestParam String code,
            @RequestParam String provider,
            @RequestParam HostingModel hostingModel,
            @RequestParam TransportProtocol transport,
            @RequestParam AuthScheme authScheme,
            @RequestParam EscrowEnvironment activeEnvironment,
            @RequestParam(required = false) String clientId,
            @RequestParam(required = false) String clientSecret,
            @RequestParam(required = false) String partnerId,
            @RequestParam(required = false) String channelId,
            @RequestParam(required = false) String publicKey,
            @RequestParam String settlementAccountNumber,
            @RequestParam String settlementAccountName,
            @RequestParam String companyId,
            @RequestParam String vaPrefix,
            @RequestParam Integer vaDigitLength,
            @RequestParam(required = false) String merchantTag,
            @RequestParam(required = false) String institutionTag,
            @RequestParam(required = false) java.math.BigDecimal settlementFee,
            @RequestParam VaAllocationStrategy allocationStrategy,
            @RequestParam Integer slotDigits,
            @RequestParam PayerPadding payerPadding,
            @RequestParam(defaultValue = "") String interbankPrefix,
            @RequestParam Map<String, String> form,
            RedirectAttributes redirectAttributes) {
        try {
            escrowAccountService.create(new EscrowAccountRequest(code, provider, hostingModel, transport, authScheme,
                    activeEnvironment, blankToNull(clientId), blankToNull(clientSecret), blankToNull(partnerId),
                    blankToNull(channelId), null, blankToNull(publicKey), null, null,
                    settlementAccountNumber, settlementAccountName, companyId, vaPrefix, vaDigitLength,
                    blankToNull(merchantTag), blankToNull(institutionTag), settlementFee,
                    allocationStrategy, slotDigits, payerPadding, interbankPrefix, submittedSettings(form)));
            redirectAttributes.addFlashAttribute("message", "Escrow account '" + code + "' created.");
            return "redirect:/admin/escrow-accounts";
        } catch (RuntimeException e) {
            redirectAttributes.addFlashAttribute("error", e.getMessage());
            return "redirect:/admin/escrow-accounts/new";
        }
    }

    @GetMapping("/{id}/edit")
    public String edit(@PathVariable String id, Model model) {
        var escrow = escrowAccountService.get(id);
        model.addAttribute("escrow", escrow);
        model.addAttribute("structuralLocked", escrowAccountService.hasVirtualAccounts(id));
        // Separate from structuralLocked: an escrow that predates gateway-side allocation has VAs and
        // an incomplete layout, and that layout still has to be recordable.
        model.addAttribute("layoutLocked", escrowAccountService.hasFrozenLayout(id));
        model.addAttribute("providers", adapters.adapters().keySet());
        if (adapters.forProvider(escrow.getProvider()).isPresent()) {
            settingsModel(model, escrow.getProvider(), escrow.getAdapterSettings());
        } else {
            model.addAttribute("settingSpecs", java.util.List.of());
            model.addAttribute("settingValues", Map.of());
            model.addAttribute("settingKeysSet", escrow.getAdapterSettings().keySet());
        }
        return "admin/escrow/edit";
    }

    @PostMapping("/{id}")
    public String update(
            @PathVariable String id,
            @RequestParam String provider,
            @RequestParam HostingModel hostingModel,
            @RequestParam TransportProtocol transport,
            @RequestParam AuthScheme authScheme,
            @RequestParam EscrowEnvironment activeEnvironment,
            @RequestParam(required = false) String clientId,
            @RequestParam(required = false) String clientSecret,
            @RequestParam(required = false) String partnerId,
            @RequestParam(required = false) String channelId,
            @RequestParam(required = false) String privateKey,
            @RequestParam(required = false) String publicKey,
            @RequestParam(required = false) String sandboxBaseUrl,
            @RequestParam(required = false) String productionBaseUrl,
            @RequestParam String settlementAccountNumber,
            @RequestParam String settlementAccountName,
            @RequestParam String companyId,
            @RequestParam String vaPrefix,
            @RequestParam Integer vaDigitLength,
            @RequestParam(required = false) String merchantTag,
            @RequestParam(required = false) String institutionTag,
            @RequestParam(required = false) java.math.BigDecimal settlementFee,
            @RequestParam VaAllocationStrategy allocationStrategy,
            @RequestParam Integer slotDigits,
            @RequestParam PayerPadding payerPadding,
            @RequestParam(defaultValue = "") String interbankPrefix,
            @RequestParam Map<String, String> form,
            RedirectAttributes redirectAttributes) {
        try {
            escrowAccountService.update(id, new EscrowUpdateRequest(provider, hostingModel, transport, authScheme,
                    activeEnvironment, blankToNull(clientId), blankToNull(clientSecret), blankToNull(partnerId),
                    blankToNull(channelId), blankToNull(privateKey), blankToNull(publicKey), blankToNull(sandboxBaseUrl),
                    blankToNull(productionBaseUrl), settlementAccountNumber, settlementAccountName, companyId, vaPrefix,
                    vaDigitLength, blankToNull(merchantTag), blankToNull(institutionTag), settlementFee,
                    allocationStrategy, slotDigits, payerPadding, interbankPrefix, submittedSettings(form)));
            redirectAttributes.addFlashAttribute("message", "Escrow updated.");
            return "redirect:/admin/escrow-accounts";
        } catch (RuntimeException e) {
            redirectAttributes.addFlashAttribute("error", e.getMessage());
            return "redirect:/admin/escrow-accounts/" + id + "/edit";
        }
    }

    @PostMapping("/{id}/enable")
    public String enable(@PathVariable String id, RedirectAttributes ra) {
        escrowAccountService.setEnabled(id, true);
        ra.addFlashAttribute("message", "Escrow enabled.");
        return "redirect:/admin/escrow-accounts";
    }

    @PostMapping("/{id}/disable")
    public String disable(@PathVariable String id, RedirectAttributes ra) {
        escrowAccountService.setEnabled(id, false);
        ra.addFlashAttribute("message", "Escrow disabled.");
        return "redirect:/admin/escrow-accounts";
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }
}
