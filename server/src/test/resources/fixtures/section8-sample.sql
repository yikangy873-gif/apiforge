with
    filted_area as (
        select
            case
                when ba.grade = 'C4' then ba.parent_id
                else ba.area_id
            end as area_id
        from
            bfm_staff_org bso
            join bfm_org bo on bso.org_Id = bo.org_id
            and bso.state = 'A'
            join bfm_area ba on bo.area_id = ba.area_id
        where
            bso.staff_id = :staffId::numeric
    )
select
    '1' as manualrecovery
from
    filted_area x
where
    x.area_id = any (
        array(
            select
                case
                    when ba.grade = 'C4' then ba.parent_id
                    else ba.area_id
                end as area_id
            from
                ids_order no
                join bfm_org bo on no.create_org_id = bo.org_id
                join bfm_area ba on bo.area_id = ba.area_id
            where
                no.order_id = :orderId
                and no.create_staff_id <> -1
        )
    );
