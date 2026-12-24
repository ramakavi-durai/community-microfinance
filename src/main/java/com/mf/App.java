package com.mf;

import java.util.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class App {
    private final JdbcTemplate db;

    public App(JdbcTemplate db) { this.db = db; }

    public static void main(String[] args) { SpringApplication.run(App.class, args); }

    record Member(String name, String phone) {}
    record Loan(int memberId, double amount, double rate, int months, String type) {}

    @Value("${app.user}") String user;
    @Value("${app.password}") String password;

    record Limit(int memberId, double amount) {}
    record Login(String username, String password) {}

    @PostMapping("/login")
    void login(@RequestBody Login l, HttpServletRequest req) {
        if (!user.equals(l.username()) || !password.equals(l.password()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        req.getSession().setAttribute("user", user);
    }

    @PostMapping("/logout")
    void logout(HttpSession session) { session.invalidate(); }

    // Every API except login needs a logged-in session
    @Bean
    WebMvcConfigurer security() {
        return new WebMvcConfigurer() {
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new HandlerInterceptor() {
                    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object h) {
                        HttpSession s = req.getSession(false);
                        if (s != null && s.getAttribute("user") != null) return true;
                        res.setStatus(401);
                        return false;
                    }
                }).addPathPatterns("/api/**").excludePathPatterns("/api/login");
            }
        };
    }

    @GetMapping("/dashboard")
    Map<String, Object> dashboard() {
        return db.queryForMap("""
            SELECT (SELECT COUNT(*) FROM members) AS members,
              (SELECT COALESCE(SUM(amount),0) FROM loans WHERE status IN ('ACTIVE','CLOSED')) AS disbursed,
              (SELECT COALESCE(SUM(amount+penalty),0) FROM repayments) AS collected,
              (SELECT COALESCE(SUM(emi*(months-paid)),0) FROM loans WHERE status='ACTIVE') AS outstanding
            """);
    }

    @GetMapping("/repayments")
    List<Map<String, Object>> repayments() {
        return db.queryForList("SELECT * FROM repayments ORDER BY id DESC");
    }

    @PostMapping("/loans/{id}/{decision}")
    void decide(@PathVariable int id, @PathVariable String decision) {
        String status = switch (decision) {
            case "approve" -> "ACTIVE";
            case "reject" -> "REJECTED";
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        };
        if (db.update("UPDATE loans SET status=?, approved_on=CURRENT_DATE WHERE id=? AND status='PENDING'", status, id) == 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    @GetMapping("/members")
    List<Map<String, Object>> members() {
        return db.queryForList("SELECT * FROM members ORDER BY id");
    }

    @PostMapping("/members")
    void addMember(@RequestBody Member m) {
        if (m.name() == null || m.name().isBlank() || m.phone() == null || m.phone().isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        db.update("INSERT INTO members(name, phone) VALUES (?, ?)", m.name(), m.phone());
    }

    @GetMapping("/limits")
    List<Map<String, Object>> limits() {
        return db.queryForList("SELECT * FROM credit_limits");
    }

    @PostMapping("/limits")
    void saveLimit(@RequestBody Limit l) {
        if (l.amount() < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        db.update("REPLACE INTO credit_limits(member_id, amount) VALUES (?, ?)", l.memberId(), l.amount());
    }

    @GetMapping("/loans")
    List<Map<String, Object>> loans() {
        return db.queryForList("SELECT l.*, m.name, COALESCE(t.type, 'Personal') AS type, (l.status='ACTIVE' AND CURRENT_DATE > DATE_ADD(l.approved_on, INTERVAL l.paid+1 MONTH)) AS overdue FROM loans l JOIN members m ON m.id = l.member_id LEFT JOIN loan_types t ON t.loan_id = l.id ORDER BY l.id");
    }

    @Transactional
    @PostMapping("/loans")
    public void addLoan(@RequestBody Loan l) {
        if (l.amount() <= 0 || l.rate() < 0 || l.months() <= 0 || l.type() == null
                || !List.of("Home", "Agriculture", "Business", "Education", "Personal").contains(l.type()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        // Available = saved limit minus loans that are pending or active
        var limit = db.queryForList(
                "SELECT amount FROM credit_limits WHERE member_id=? FOR UPDATE", Double.class, l.memberId());
        Double used = db.queryForObject(
                "SELECT COALESCE(SUM(amount),0) FROM loans WHERE member_id=? AND status IN ('PENDING','ACTIVE')",
                Double.class, l.memberId());
        if (limit.isEmpty() || l.amount() > limit.get(0) - used)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        double r = l.rate() / 1200;
        double emi = r == 0 ? l.amount() / l.months()
                : l.amount() * r / (1 - Math.pow(1 + r, -l.months()));
        db.update("INSERT INTO loans(member_id, amount, rate, months, emi) VALUES (?,?,?,?,?)",
                l.memberId(), l.amount(), l.rate(), l.months(), emi);
        // Same transaction, so LAST_INSERT_ID() is the loan just added
        db.update("INSERT INTO loan_types(loan_id, type) VALUES (LAST_INSERT_ID(), ?)", l.type());
    }

    @Transactional
    @PostMapping("/loans/{id}/pay")
    public void pay(@PathVariable int id) {
        var rows = db.queryForList("""
            SELECT emi, months, paid, CURRENT_DATE > DATE_ADD(approved_on, INTERVAL paid+1 MONTH) AS late
            FROM loans WHERE id=? AND status='ACTIVE' FOR UPDATE""", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var l = rows.get(0);
        int paid = ((Number) l.get("paid")).intValue() + 1;
        int penalty = ((Number) l.get("late")).intValue() == 1 ? 100 : 0;
        db.update("INSERT INTO repayments(loan_id, amount, penalty, paid_on) VALUES (?,?,?,CURRENT_DATE)",
                id, l.get("emi"), penalty);
        String status = paid == ((Number) l.get("months")).intValue() ? "CLOSED" : "ACTIVE";
        db.update("UPDATE loans SET paid=?, status=? WHERE id=?", paid, status, id);
    }
}
