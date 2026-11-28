package ceui.lisa.fragments;

import android.content.Intent;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.Toolbar;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentPagerAdapter;

import ceui.lisa.R;
import ceui.lisa.activities.Shaft;
import ceui.lisa.activities.TemplateActivity;
import ceui.lisa.databinding.ViewpagerWithTablayoutBinding;
import ceui.lisa.utils.MyOnTabSelectedListener;
import ceui.lisa.utils.Params;
import ceui.pixiv.pnr.PnrNovelFeedFragment;
import ceui.pixiv.pnr.PnrPrefs;
import ceui.pixiv.ui.home.RecmdNovelFeedFragment;
import ceui.pixiv.ui.trending.HotTagsFeedFragment;
import ceui.pixiv.ui.navigation.TemplateRoute;

public class FragmentNewNovel extends BaseFragment<ViewpagerWithTablayoutBinding> {

    @Override
    public void initLayout() {
        mLayoutID = R.layout.viewpager_with_tablayout;
    }

    @NonNull
    @Override
    protected ViewpagerWithTablayoutBinding bindView(@NonNull View root) {
        return ViewpagerWithTablayoutBinding.bind(root);
    }

    @Override
    public void initView() {
        final boolean hotTagsFirst = Shaft.sSettings.isRecommendHotTagsFirst();
        final String[] baseTitles = new String[]{
                Shaft.getContext().getString(R.string.recommend_illust),
                Shaft.getContext().getString(R.string.hot_tag)
        };
        final Fragment[] baseFragments = new Fragment[]{
                new RecmdNovelFeedFragment(),
                HotTagsFeedFragment.newInstance(Params.TYPE_NOVEL)
        };
        if (hotTagsFirst) {
            String title = baseTitles[0];
            baseTitles[0] = baseTitles[1];
            baseTitles[1] = title;
            Fragment fragment = baseFragments[0];
            baseFragments[0] = baseFragments[1];
            baseFragments[1] = fragment;
        }
        final boolean pnrFirst = PnrPrefs.INSTANCE.getEnabled();
        final String pnrTitle = Shaft.getContext().getString(R.string.pnr_tab_title);
        final String[] TITLES = pnrFirst
                ? new String[]{pnrTitle, baseTitles[0], baseTitles[1]}
                : new String[]{baseTitles[0], baseTitles[1], pnrTitle};
        final Fragment[] mFragments = pnrFirst
                ? new Fragment[]{new PnrNovelFeedFragment(), baseFragments[0], baseFragments[1]}
                : new Fragment[]{baseFragments[0], baseFragments[1], new PnrNovelFeedFragment()};
        final long[] tabIds = pnrFirst
                ? new long[]{2L, hotTagsFirst ? 1L : 0L, hotTagsFirst ? 0L : 1L}
                : new long[]{hotTagsFirst ? 1L : 0L, hotTagsFirst ? 0L : 1L, 2L};
        baseBind.toolbarTitle.setText(R.string.type_novel);
        baseBind.toolbar.setNavigationOnClickListener(v -> finish());
        baseBind.toolbar.inflateMenu(R.menu.fragment_left);
        baseBind.toolbar.setOnMenuItemClickListener(new Toolbar.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                if (item.getItemId() == R.id.action_search) {
                    Intent intent = new Intent(mContext, TemplateActivity.class);
                    intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SEARCH.key);
                    startActivity(intent);
                    return true;
                }
                return false;
            }
        });
        baseBind.viewPager.setAdapter(new FragmentPagerAdapter(getChildFragmentManager(),
                FragmentPagerAdapter.BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT) {
            @NonNull
            @Override
            public Fragment getItem(int i) {
                return mFragments[i];
            }

            // 身份跟随内容而非位置，避免改顺序后恢复出标题与内容不一致的页签。
            @Override
            public long getItemId(int position) {
                return tabIds[position];
            }

            @NonNull
            @Override
            public Object instantiateItem(@NonNull ViewGroup container, int position) {
                Fragment fragment = (Fragment) super.instantiateItem(container, position);
                // 恢复时复用的 Fragment 也要交给重选回顶和首页刷新。
                mFragments[position] = fragment;
                return fragment;
            }

            @Override
            public int getCount() {
                return TITLES.length;
            }

            @NonNull
            @Override
            public CharSequence getPageTitle(int position) {
                return TITLES[position];
            }
        });
        baseBind.tabLayout.setupWithViewPager(baseBind.viewPager);
        MyOnTabSelectedListener listener = new MyOnTabSelectedListener(mFragments);
        baseBind.tabLayout.addOnTabSelectedListener(listener);
    }
}
