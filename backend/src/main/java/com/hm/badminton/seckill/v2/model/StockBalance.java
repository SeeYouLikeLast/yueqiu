package com.hm.badminton.seckill.v2.model;

/** The dedicated pool owns quota once removed from the ordinary pool. */
public record StockBalance(int total, int available, int locked, int sold) {
    public StockBalance {
        if (total < 0 || available < 0 || locked < 0 || sold < 0 ||
                (long) total != (long) available + locked + sold) {
            throw new IllegalArgumentException("stock must be nonnegative and total=available+locked+sold");
        }
    }
}
