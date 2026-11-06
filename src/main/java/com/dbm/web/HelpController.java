package com.dbm.web;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 使用帮助页面：纯静态说明，不需要任何额外数据。
 */
@Controller
public class HelpController {

    @GetMapping("/help")
    public String page(Model model) {
        model.addAttribute("pageTitle", "使用帮助");
        model.addAttribute("breadcrumb", "系统");
        return "help";
    }
}
