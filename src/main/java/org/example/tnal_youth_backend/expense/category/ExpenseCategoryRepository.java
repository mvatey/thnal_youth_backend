package org.example.tnal_youth_backend.expense.category;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ExpenseCategoryRepository
        extends JpaRepository<ExpenseCategory, Short> {

    // What the expense form offers: active categories, in the order they were
    // added (travel, food, accommodation, other ...).
    List<ExpenseCategory> findAllByIsActiveTrueOrderByIdAsc();

    // Admin management needs every row, active or not.
    List<ExpenseCategory> findAllByOrderByIdAsc();

    boolean existsByCodeIgnoreCase(String code);
}
