package org.example.tnal_youth_backend.expense.controller;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.example.tnal_youth_backend.common.response.ApiResponse;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ActivityOption;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ExpenseList;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.MyBranches;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.PeopleList;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.PersonDetail;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.SaveRequest;
import org.example.tnal_youth_backend.expense.service.PersonalExpenseService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/personal-expenses")
@RequiredArgsConstructor
@Tag(name = "Personal expenses")
public class PersonalExpenseController {

    private static final String READ_ACCESS =
            "hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','MEMBER','VIEWER')";
    // Admin only reviews other people's expenses; they don't record their own.
    private static final String WRITE_ACCESS =
            "hasAnyRole('SECRETARY','BRANCH_LEADER','MEMBER')";
    private static final String PEOPLE_ACCESS =
            "hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')";

    private final PersonalExpenseService service;

    @GetMapping("/activities")
    @PreAuthorize(READ_ACCESS)
    public ApiResponse<List<ActivityOption>> activities() {
        return ApiResponse.ok(service.activities());
    }

    // The branches the signed-in person may record an expense under.
    @GetMapping("/branches")
    @PreAuthorize(READ_ACCESS)
    public ApiResponse<MyBranches> branches() {
        return ApiResponse.ok(service.myBranches());
    }

    // The signed-in person's own expenses.
    @GetMapping("/mine")
    @PreAuthorize(READ_ACCESS)
    public ApiResponse<ExpenseList> mine(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate from,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate to,
            @RequestParam(required = false) String search
    ) {
        return ApiResponse.ok(service.mine(from, to, search));
    }

    // Save the grid: new and changed rows, plus the rows taken out of it.
    @PutMapping("/mine")
    @PreAuthorize(WRITE_ACCESS)
    public ApiResponse<Integer> save(@RequestBody SaveRequest request) {
        return ApiResponse.ok(service.save(request));
    }

    // Everyone in scope with at least one expense, with their totals.
    @GetMapping("/people")
    @PreAuthorize(PEOPLE_ACCESS)
    public ApiResponse<PeopleList> people(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate from,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate to,
            @RequestParam(required = false) String search
    ) {
        return ApiResponse.ok(service.people(from, to, search));
    }

    // One person's expenses, read-only.
    @GetMapping("/people/{userId}")
    @PreAuthorize(PEOPLE_ACCESS)
    public ApiResponse<PersonDetail> detail(
            @PathVariable Long userId,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate from,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate to,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Long branchId
    ) {
        return ApiResponse.ok(service.detail(userId, from, to, search, branchId));
    }
}
