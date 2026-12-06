package com.daksh.RateLimiter.demo;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Sample endpoints for trying out the rate limiter. No real persistence. */
@RestController
@RequestMapping("/api/orders")
public class DemoController {

    @GetMapping
    public List<Map<String, Object>> listOrders() {
        return List.of(order(1), order(2));
    }

    @GetMapping("/{id}")
    public Map<String, Object> getOrder(@PathVariable long id) {
        return order(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createOrder(@RequestBody(required = false) Map<String, Object> body) {
        return order(42);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteOrder(@PathVariable long id) {
    }

    private static Map<String, Object> order(long id) {
        return Map.of("id", id, "item", "sample-item-" + id, "quantity", 1);
    }
}
