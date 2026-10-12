with
    filtered_account as (
        select distinct on (acct ->> 'mssEmpNo')
            a.order_id, a.create_time, a.account_items, a.title, a.reason, a.business_system_code, a.business_system_name, a.business_system_level, a.approval_account_type, a.sensitive_perm_require, a.high_perm_account, a.biz_system_belong, a.liaison_staff_names, a.liaison_staff_ids, a.liaison_emp_nos, a.direct_leader_staff_id, a.direct_leader_staff_name, a.direct_leader_emp_no, a.system_leader_staff_id, a.system_leader_staff_name, a.system_leader_emp_no, a.packager_staff_id, a.packager_staff_name, a.packager_emp_no, a.auditor_staff_id, a.auditor_staff_name, a.auditor_emp_no,
            jsonb_set(
                jsonb_set(
                    jsonb_set(acct, '{ticketType}', to_jsonb('extend'::text)),
                    '{permissionFrom}',
                    to_jsonb(to_char(current_timestamp, 'yyyy-mm-dd hh24:mi:ss'))
                ),
                '{permissionTo}',
                to_jsonb(
                    to_char(current_timestamp + (x ->> 'postponeDays' || ' day')::interval, 'yyyy-mm-dd hh24:mi:ss')
                )
            ) as items,
            jsonb_build_object(
                'name',
                acct ->> 'name',
                'staffId',
                acct ->> 'staffId',
                'mssEmpNo',
                acct ->> 'mssEmpNo',
                'accountName',
                acct ->> 'accountName',
                'personnelId',
                acct ->> 'personnelId',
                'permissionLevel',
                acct ->> 'permissionLevel',
                'businessSystemCode',
                acct ->> 'businessSystemCode'
            ) as grouped
        from
            jsonb_array_elements(:accountItems::jsonb) as x
            join account_order_info as a on true
            join lateral jsonb_array_elements(a.account_items) as acct
                on x ->> 'mssEmpNo' = acct ->> 'mssEmpNo'
                and x ->> 'assetType' = acct ->> 'assetType'
                and x ->> 'businessSystemCode' = acct ->> 'businessSystemCode'
                and acct ->> 'ticketType' in ('register', 'extend', 'elevate')
        order by acct ->> 'mssEmpNo', a.create_time desc
    )
select
    b.title as title,
    b.reason as reason,
    jsonb_build_array('extend') as ticketTypes,
    b.business_system_code as businessSystemCode,
    b.business_system_name as businessSystemName,
    b.business_system_level as businessSystemLevel,
    b.approval_account_type as approvalAccountType,
    b.sensitive_perm_require as sensitivePermRequire,
    b.high_perm_account as highPermAccount,
    b.biz_system_belong as bizSystemBelong,
    :staffId::bigint as applicantStaffId,
    :staffName as applicantStaffName,
    :mssEmpNo as applicantEmpNo,
    b.liaison_staff_names as liaisonStaffNames,
    b.liaison_staff_ids as liaisonStaffIds,
    b.liaison_emp_nos as liaisonEmpNos,
    b.direct_leader_staff_id as directLeaderStaffId,
    b.direct_leader_staff_name as directLeaderStaffName,
    b.direct_leader_emp_no as directLeaderEmpNo,
    b.system_leader_staff_id as systemLeaderStaffId,
    b.system_leader_staff_name as systemLeaderStaffName,
    b.system_leader_emp_no as systemLeaderEmpNo,
    b.packager_staff_id as packagerStaffId,
    b.packager_staff_name as packagerStaffName,
    b.packager_emp_no as packagerEmpNo,
    b.auditor_staff_id as auditorStaffId,
    b.auditor_staff_name as auditorStaffName,
    b.auditor_emp_no as auditorEmpNo,
    (select jsonb_agg(items) from filtered_account) as accountItems,
    (select jsonb_build_object('extend', jsonb_agg(grouped)) from filtered_account) as itemsByTicketType
from filtered_account as b
limit 1;
