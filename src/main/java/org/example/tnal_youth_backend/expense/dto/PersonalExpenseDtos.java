package org.example.tnal_youth_backend.expense.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Request and response shapes for personal expenses (money a person spends
 * out of their own pocket). Grouped in one file because each is tiny.
 */
public final class PersonalExpenseDtos {

    private PersonalExpenseDtos() {
    }

    // ----------------------------------------------------------------
    // Responses
    // ----------------------------------------------------------------

    public record ActivityOption(
            Long id,
            String titleKm,
            String titleEn,
            OffsetDateTime startsAt
    ) {
    }

    public record FileInfo(
            Long id,
            String originalName,
            String mimeType,
            Long sizeBytes
    ) {
    }

    public record ExpenseItem(
            Long id,
            String name,
            BigDecimal amountKhr,
            BigDecimal amountUsd,
            Long activityId,
            String activityTitleKm,
            String activityTitleEn,
            LocalDate spentOn,
            Long branchId,
            String branchNameKm,
            String branchNameEn,
            List<FileInfo> files
    ) {
    }

    /** A branch an expense can be recorded under. */
    public record BranchOption(
            Long id,
            String nameKm,
            String nameEn
    ) {
    }

    /** The branches the signed-in person may record under, and the usual one. */
    public record MyBranches(
            List<BranchOption> items,
            Long defaultId
    ) {
    }

    /** Totals are kept per currency; riel and USD are never converted. */
    public record Totals(
            BigDecimal totalKhr,
            BigDecimal totalUsd,
            long count
    ) {
    }

    public record ExpenseList(
            List<ExpenseItem> items,
            Totals totals
    ) {
    }

    /**
     * One row of the people list: someone with at least one expense under a
     * branch. A person with expenses under two branches has two rows.
     */
    public record PersonRow(
            Long userId,
            String nameKm,
            String nameEn,
            Long branchId,
            String branchNameKm,
            String branchNameEn,
            BigDecimal totalKhr,
            BigDecimal totalUsd,
            long count
    ) {
    }

    public record PeopleList(
            List<PersonRow> items,
            Totals totals
    ) {
    }

    public record PersonDetail(
            Long userId,
            String nameKm,
            String nameEn,
            String branchNameKm,
            String branchNameEn,
            List<ExpenseItem> items,
            Totals totals
    ) {
    }

    // ----------------------------------------------------------------
    // Requests
    // ----------------------------------------------------------------

    /**
     * One row of the grid. A null id is a new row; a set id edits that
     * (own) expense.
     */
    public record ExpenseRow(
            Long id,
            String name,
            BigDecimal amountKhr,
            BigDecimal amountUsd,
            Long activityId,
            LocalDate spentOn,
            Long branchId,
            List<Long> fileIds
    ) {
    }

    /** The grid's Save: rows to add or change, and rows removed from it. */
    public record SaveRequest(
            List<ExpenseRow> rows,
            List<Long> deletedIds
    ) {
    }
}
