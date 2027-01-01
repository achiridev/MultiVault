UPDATE public.tenant_usage tu
   SET user_count = (
       SELECT COUNT(*)
         FROM public.tenant_member tm
        WHERE tm.tenant_id = tu.tenant_id
          AND tm.is_active
   );

CREATE OR REPLACE FUNCTION fn_tenant_member_usage()
RETURNS TRIGGER AS $$
DECLARE
    affected INTEGER;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.is_active THEN
            UPDATE public.tenant_usage tu
               SET user_count = tu.user_count + 1,
                   updated_at = now()
              FROM public.tenant t
              JOIN public.plan p ON p.id = t.current_plan_id
             WHERE tu.tenant_id = NEW.tenant_id
               AND t.id = tu.tenant_id
               AND tu.user_count < p.max_users;
            GET DIAGNOSTICS affected = ROW_COUNT;
            IF affected = 0 THEN
                RAISE EXCEPTION 'plan_user_limit_exceeded tenant=%', NEW.tenant_id
                    USING ERRCODE = 'MV001';
            END IF;
        END IF;
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.is_active IS DISTINCT FROM NEW.is_active THEN
            IF NEW.is_active THEN
                UPDATE public.tenant_usage tu
                   SET user_count = tu.user_count + 1,
                       updated_at = now()
                  FROM public.tenant t
                  JOIN public.plan p ON p.id = t.current_plan_id
                 WHERE tu.tenant_id = NEW.tenant_id
                   AND t.id = tu.tenant_id
                   AND tu.user_count < p.max_users;
                GET DIAGNOSTICS affected = ROW_COUNT;
                IF affected = 0 THEN
                    RAISE EXCEPTION 'plan_user_limit_exceeded tenant=%', NEW.tenant_id
                        USING ERRCODE = 'MV001';
                END IF;
            ELSE
                UPDATE public.tenant_usage
                   SET user_count = GREATEST(user_count - 1, 0),
                       updated_at = now()
                 WHERE tenant_id = NEW.tenant_id;
            END IF;
        END IF;
        RETURN NEW;
    ELSIF TG_OP = 'DELETE' THEN
        IF OLD.is_active THEN
            UPDATE public.tenant_usage
               SET user_count = GREATEST(user_count - 1, 0),
                   updated_at = now()
             WHERE tenant_id = OLD.tenant_id
               AND EXISTS (SELECT 1 FROM public.tenant t WHERE t.id = OLD.tenant_id);
        END IF;
        RETURN OLD;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_tenant_member_usage ON tenant_member;

CREATE TRIGGER trg_tenant_member_usage
BEFORE INSERT OR UPDATE OF is_active OR DELETE ON tenant_member
FOR EACH ROW EXECUTE FUNCTION fn_tenant_member_usage();
