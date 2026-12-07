package com.dongpiandi.kuaishoutv

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.RecyclerView
import com.dongpiandi.kuaishoutv.databinding.ActivitySearchBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SearchActivity : DesignPointsActivity() {
    companion object {
        internal const val EXTRA_KEYWORD = "search_keyword"
        private const val AUTO_PAGE_RESULT_LIMIT = 60
        private const val SUBMITTED_KEYWORD = "submitted_keyword"
        private const val PHONE_PANEL_OPEN = "phone_panel_open"
    }

    private lateinit var binding: ActivitySearchBinding
    private val searchViewModel by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer { HomeViewModel((application as KuaishouTvApplication).content) }
        })[HomeViewModel::class.java]
    }
    private val adapter = HomeRowAdapter(::playResult)
    private val navigationImagePause by lazy { NavigationImagePause(this) }
    private var phoneSearchJob: Job? = null
    private var phonePanelOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.list.configureContentGrid(rows = true)
        binding.list.adapter = adapter
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) navigationImagePause.resumeWhenIdle(recyclerView)
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lastRow = (0 until recyclerView.childCount).maxOfOrNull { index ->
                    recyclerView.getChildAdapterPosition(recyclerView.getChildAt(index))
                } ?: return
                requestMore(lastRow)
            }
        })
        binding.confirm.setOnClickListener { submitSearch(binding.keyword.text.toString()) }
        binding.keyword.setOnEditorActionListener { _, action, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER || event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (action == EditorInfo.IME_ACTION_SEARCH || enter && event?.action == KeyEvent.ACTION_DOWN) {
                submitSearch(binding.keyword.text.toString())
                true
            } else enter
        }
        binding.phoneToggle.setOnClickListener {
            phonePanelOpen = !phonePanelOpen
            updatePhonePanel()
            if (phonePanelOpen) startPhoneSearch() else stopPhoneSearch()
        }

        val submitted = savedInstanceState?.getString(SUBMITTED_KEYWORD).orEmpty()
        if (savedInstanceState == null) {
            binding.keyword.setText(intent.getStringExtra(EXTRA_KEYWORD).orEmpty())
            binding.keyword.setSelection(binding.keyword.length())
            binding.keyword.requestFocus()
        } else if (submitted.isNotEmpty() && searchViewModel.state.value.keyword.isEmpty()) {
            searchViewModel.show(HomeSection.SEARCH, keyword = submitted)
        }
        if (submitted.isNotEmpty()) setSearchResult(submitted)
        phonePanelOpen = savedInstanceState?.getBoolean(PHONE_PANEL_OPEN) == true
        updatePhonePanel()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { searchViewModel.state.collect(::render) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SUBMITTED_KEYWORD, searchViewModel.state.value.keyword)
        outState.putBoolean(PHONE_PANEL_OPEN, phonePanelOpen)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        binding.list.requestContentCovers()
        binding.list.requestCardPrewarm()
        if (phonePanelOpen) startPhoneSearch()
    }

    override fun onPause() {
        stopPhoneSearch()
        navigationImagePause.release()
        binding.list.cancelContentGridKey()
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized) {
            val grid = binding.list
            if (grid.hasFocus() || event.action == KeyEvent.ACTION_UP) {
                grid.onContentGridKey(event)
                navigationImagePause.onKeyEvent(event, grid)
            }
            if (event.action == KeyEvent.ACTION_DOWN && grid.hasFocus()) {
                val row = grid.findFocus()?.let { grid.findContainingViewHolder(it)?.bindingAdapterPosition }
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && row == 0) {
                    if (event.repeatCount == 0) {
                        binding.confirm.requestFocus()
                        grid.cancelContentGridKey()
                    }
                    return true
                }
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0 && row != null) {
                    requestMore(row)
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun submitSearch(text: String) {
        val keyword = text.trim()
        if (keyword.isEmpty()) {
            binding.keyword.requestFocus()
            binding.keyword.error = getString(R.string.search_hint)
            return
        }
        val current = searchViewModel.state.value
        if (current.loading && current.keyword == keyword) return
        binding.keyword.setText(keyword)
        binding.keyword.setSelection(keyword.length)
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(binding.keyword.windowToken, 0)
        if (binding.keyword.hasFocus() || binding.list.hasFocus()) binding.confirm.requestFocus()
        binding.list.stopScroll()
        binding.list.setSelectedPosition(0)
        setSearchResult(keyword)
        searchViewModel.show(HomeSection.SEARCH, keyword = keyword)
        render(searchViewModel.state.value)
    }

    private fun setSearchResult(keyword: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_KEYWORD, keyword))
    }

    private fun render(page: HomePageState) {
        if (page.section != HomeSection.SEARCH) return
        val status = when {
            page.searchVerificationRequired -> getString(R.string.search_verification_required)
            page.error != null -> getString(R.string.search_error, page.error)
            page.loading && page.cards.isEmpty() -> getString(R.string.search_loading)
            page.loading -> getString(R.string.search_loading_more)
            page.cards.isEmpty() -> getString(R.string.search_no_results)
            else -> null
        }
        binding.resultTitle.text = getString(R.string.search_result_title, page.keyword)
        binding.resultTitle.isVisible = true
        binding.status.text = status
        binding.status.isVisible = status != null
        adapter.submit(page.cards)
        binding.list.isVisible = page.cards.isNotEmpty()
    }

    private fun requestMore(row: Int) {
        val page = searchViewModel.state.value
        if (row < 0 || !page.hasMore || page.loading || page.cards.isEmpty()) return
        if (page.cards.size >= AUTO_PAGE_RESULT_LIMIT) return
        val lastCard = ((row + 1) * VIDEO_GRID_COLUMNS - 1).coerceAtMost(page.cards.lastIndex)
        searchViewModel.requestMore(lastCard)
    }

    private fun playResult(index: Int) {
        val results = searchViewModel.state.value.cards
        if (results.getOrNull(index) == null) return
        PlaybackQueue.items = results
        PlaybackQueue.index = index
        PlaybackQueue.homeFeed = null
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }

    private fun updatePhonePanel() {
        binding.phonePanel.isVisible = phonePanelOpen
        binding.phoneToggle.setText(if (phonePanelOpen) R.string.search_phone_close else R.string.search_phone_open)
    }

    private fun startPhoneSearch() {
        if (phoneSearchJob?.isActive == true) return
        binding.phoneHelp.setText(R.string.search_phone_starting)
        phoneSearchJob = lifecycleScope.launch {
            runPhoneSearch(this@SearchActivity, onReady = { url, qr ->
                binding.phoneQr.setImageBitmap(qr)
                binding.phoneQr.isVisible = true
                binding.phoneUrl.text = url
                binding.phoneUrl.isVisible = true
                binding.phoneHelp.setText(R.string.search_phone_help)
            }, onKeyword = ::submitSearch)
            binding.phoneHelp.setText(R.string.search_phone_unavailable)
        }
    }

    private fun stopPhoneSearch() {
        phoneSearchJob?.cancel()
        phoneSearchJob = null
        binding.phoneQr.setImageDrawable(null)
        binding.phoneQr.isVisible = false
        binding.phoneUrl.isVisible = false
    }
}
