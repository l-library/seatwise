ALTER TABLE zone
    ADD COLUMN layout_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN layout_image MEDIUMBLOB,
    ADD COLUMN layout_media_type VARCHAR(32),
    ADD COLUMN layout_width INT,
    ADD COLUMN layout_height INT;

ALTER TABLE seat
    ADD COLUMN layout_x DOUBLE,
    ADD COLUMN layout_y DOUBLE,
    ADD CONSTRAINT ck_seat_layout_coordinates CHECK (
        (layout_x IS NULL AND layout_y IS NULL)
        OR (layout_x IS NOT NULL AND layout_y IS NOT NULL
            AND layout_x BETWEEN 0 AND 1 AND layout_y BETWEEN 0 AND 1)
    );
