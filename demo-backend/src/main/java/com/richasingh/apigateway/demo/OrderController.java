package com.richasingh.apigateway.demo;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A tiny in-memory "orders" resource, so the demo has a realistic CRUD API behind the gateway. Data lives only in
 * this process and is lost on restart; the number of stored orders is capped.
 */
@RestController
@RequestMapping("/orders")
public class OrderController {

    static final int MAX_ORDERS = 1_000;

    /** An order as stored and returned. */
    public record Order(long id, String item, int quantity, BigDecimal price) {
    }

    /** The body of {@code POST /orders}. */
    public record NewOrder(String item, Integer quantity, BigDecimal price) {
    }

    private final Map<Long, Order> orders = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

    @GetMapping
    public List<Order> list() {
        return orders.values().stream().sorted(Comparator.comparingLong(Order::id)).toList();
    }

    @GetMapping("/{id}")
    public Order get(@PathVariable long id) {
        Order order = orders.get(id);
        if (order == null) {
            throw new DemoException(HttpStatus.NOT_FOUND, "Order not found");
        }
        return order;
    }

    @PostMapping
    public ResponseEntity<Order> create(@RequestBody NewOrder request) {
        if (request.item() == null || request.item().isBlank() || request.item().length() > 100
                || request.quantity() == null || request.quantity() < 1 || request.quantity() > 1_000
                || request.price() == null || request.price().signum() < 0) {
            throw new DemoException(HttpStatus.BAD_REQUEST,
                    "item (1-100 chars), quantity (1-1000) and a non-negative price are required");
        }
        if (orders.size() >= MAX_ORDERS) {
            throw new DemoException(HttpStatus.INSUFFICIENT_STORAGE, "The demo stores at most 1000 orders");
        }
        Order order = new Order(ids.incrementAndGet(), request.item().strip(), request.quantity(), request.price());
        orders.put(order.id(), order);
        return ResponseEntity.created(URI.create("/orders/" + order.id())).body(order);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        if (orders.remove(id) == null) {
            throw new DemoException(HttpStatus.NOT_FOUND, "Order not found");
        }
        return ResponseEntity.noContent().build();
    }
}
